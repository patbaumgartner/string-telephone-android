package com.patbaumgartner.stringtelephone

import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

/**
 * Group-call lifecycle (Phase 20, ADR-0014): one confbridge bridge per call,
 * created on demand over AMI and destroyed when the last participant leaves.
 *
 * The rules from the ADR:
 *  - any member may start; the bridge id is generated here, never supplied
 *    by a client;
 *  - membership is the only authorisation — non-members get 404;
 *  - one active call per group (the bridge is the call; a second starter
 *    idempotently gets the running call back); members may join a call that
 *    is already running;
 *  - every state change fans out to the members through the realtime hub so
 *    devices ring, stop ringing and show "in call" without polling.
 */
data class GroupCallStart(val call: GroupCallRecord, val created: Boolean)

class GroupCallService(
    private val tx: TransactionTemplate,
    private val groups: Groups,
    private val calls: GroupCalls,
    private val pbx: PbxGateway,
    private val hub: WsHub,
    private val accounts: AccountService,
    private val users: Users,
) {
    private val log = org.slf4j.LoggerFactory.getLogger(GroupCallService::class.java)

    /**
     * Starts a group call: opens the bridge on the PBX first (explicit 503 on
     * failure — never a half-open call), then records it in one narrowly
     * scoped transaction, then fans the invite. Ringing semantics are the
     * clients' business; the frame lists every member so each device can
     * decide locally (ADR-0014 rule 5: busy members auto-decline).
     */
    fun start(groupId: String, caller: String, withVideo: Boolean): GroupCallStart {
        val group = memberGroup(caller, groupId)
        calls.activeForGroup(groupId)?.let { return GroupCallStart(it, created = false) }
        val bridgeId = calls.newBridgeId()
        accounts.withReconcileLock { pbx.openConference(bridgeId, withVideo) }
        val now = System.currentTimeMillis()
        try {
            tx.executeWithoutResult {
                calls.open(bridgeId, groupId, caller, withVideo, now)
            }
        } catch (error: DataIntegrityViolationException) {
            // A concurrent first start won the unique active-row race.
            runCatching { accounts.withReconcileLock { pbx.destroyConference(bridgeId) } }
            return GroupCallStart(calls.activeForGroup(groupId) ?: throw error, created = false)
        } catch (error: Exception) {
            // The row is the source of truth; a bridge without a row is a leak.
            runCatching { accounts.withReconcileLock { pbx.destroyConference(bridgeId) } }
            throw error
        }
        hub.broadcastGroupCallInvite(groupId, bridgeId, caller, group.memberNames() - caller, withVideo)
        return GroupCallStart(calls.find(bridgeId)!!, created = true)
    }

    /**
     * Joins a running call. Membership-checked like every group path; the
     * PBX join is the INVITE the app already dialled (`conf-<id>`), so the
     * API only records the participant and reports the call state.
     */
    fun join(groupId: String, bridgeId: String, member: String): GroupCallRecord {
        val group = memberGroup(member, groupId)
        val call = existingCall(groupId, bridgeId)
        calls.join(bridgeId, member, System.currentTimeMillis())
        // State goes to every group member, not only the bridge: the members
        // who still ring are exactly the ones that must stop ringing.
        hub.broadcastGroupCallState(
            groupId, bridgeId,
            state = "joined", by = member,
            members = group.memberNames(),
        )
        return call
    }

    /**
     * Leaves a call. When the last participant is gone the bridge is
     * destroyed and the call row ended, so nothing leaks (ADR-0014 rule 2).
     */
    fun leave(groupId: String, bridgeId: String, member: String) {
        val group = memberGroup(member, groupId)
        existingCall(groupId, bridgeId)
        val now = System.currentTimeMillis()
        val remaining = calls.leave(bridgeId, member, now)
        if (remaining.isNotEmpty()) {
            hub.broadcastGroupCallState(groupId, bridgeId, "left", member, group.memberNames())
            return
        }

        // A best-effort REST join may have failed while the member's SIP leg
        // succeeded. Never kick that live member merely because their database
        // row is missing; reconcile authorized PBX participants before ending.
        val call = calls.find(bridgeId) ?: return
        val actual = runCatching { accounts.withReconcileLock { pbx.conferenceMembers(bridgeId) } }
            .getOrElse {
                log.warn("Bridge {} participants could not be checked after {} left: {}", bridgeId, member, it.message)
                hub.broadcastGroupCallState(groupId, bridgeId, "left", member, group.memberNames())
                return
            }
        val stillPresent = reconcileParticipants(call, actual - member, now)
        if (stillPresent.isEmpty()) end(groupId, bridgeId, reason = "last-member-left", by = member)
        else hub.broadcastGroupCallState(groupId, bridgeId, "left", member, group.memberNames())
    }

    /**
     * Ends the call: destroys the bridge (PBX truth first — a failed destroy
     * keeps the call visibly pending and the retry loop reclaims it), then
     * closes the row, then tells the group.
     */
    fun end(groupId: String, bridgeId: String, reason: String, by: String) {
        calls.requestEnd(bridgeId, System.currentTimeMillis())
        accounts.withReconcileLock { pbx.destroyConference(bridgeId) }
        calls.end(bridgeId, System.currentTimeMillis())
        // Every member learns the call is over only after media actually stopped.
        val members = groups.find(groupId)?.let { groups.withMembers(it).memberNames() } ?: emptyList()
        hub.broadcastGroupCallState(groupId, bridgeId, "ended", by, members, reason)
    }

    /** Retries pending destroys and closes empty bridges after the initial dial grace. */
    @org.springframework.scheduling.annotation.Scheduled(initialDelay = 15_000, fixedDelay = 15_000)
    fun reconcile() {
        val now = System.currentTimeMillis()
        calls.active().forEach { call ->
            if (call.endRequestedAt != null) {
                runCatching { end(call.groupId, call.bridgeId, "last-member-left", call.starter) }
                    .onFailure { log.warn("Bridge {} destroy is still pending: {}", call.bridgeId, it.message) }
                return@forEach
            }
            if (now - call.startedAt < START_GRACE_MS) return@forEach
            val actual = runCatching { accounts.withReconcileLock { pbx.conferenceMembers(call.bridgeId) } }
                .getOrElse { return@forEach }
            val remaining = reconcileParticipants(call, actual, now)
            if (remaining.isEmpty()) {
                val reason = if (actual.isEmpty()) "no-pbx-participants" else "no-authorized-pbx-participants"
                runCatching { end(call.groupId, call.bridgeId, reason, "reconciler") }
                    .onFailure { log.warn("Empty bridge {} could not be reclaimed: {}", call.bridgeId, it.message) }
            }
        }
    }

    /** Removes stale rows and restores authorized live legs whose best-effort REST join was missed. */
    private fun reconcileParticipants(call: GroupCallRecord, actual: List<String>, now: Long): List<String> {
        val actualNames = actual.toSet()
        val recorded = calls.participants(call.bridgeId).map { it.username }.toSet()
        (recorded - actualNames).forEach { username -> calls.leave(call.bridgeId, username, now) }
        val missing = actualNames.filter { username ->
            username !in recorded && conferenceAccess(call.bridgeId, username)
        }
        missing.forEach { username -> calls.join(call.bridgeId, username, now) }
        return calls.participants(call.bridgeId).map { it.username }
    }

    /** Authorizes the actual SIP entrance against live membership, not a REST join record. */
    fun conferenceAccess(bridgeId: String, username: String): Boolean {
        val call = calls.find(bridgeId) ?: return false
        return call.endedAt == null && users.find(username)?.active == true && groups.isMember(call.groupId, username)
    }

    /** The group's active call for the "call in progress" UI hint; membership-checked. */
    fun activeCall(groupId: String, member: String): GroupCallRecord? {
        memberGroup(member, groupId)
        return calls.activeForGroup(groupId)
    }

    private fun memberGroup(member: String, groupId: String): GroupWithMembers {
        val group = groups.find(groupId) ?: throw ApiFailure(HttpStatus.NOT_FOUND, "no such group")
        val withMembers = groups.withMembers(group)
        if (!withMembers.isMember(member)) throw ApiFailure(HttpStatus.NOT_FOUND, "no such group")
        return withMembers
    }

    /** The call must exist and belong to the group in the path. */
    private fun existingCall(groupId: String, bridgeId: String): GroupCallRecord {
        val call = calls.find(bridgeId) ?: throw ApiFailure(HttpStatus.NOT_FOUND, "no such call")
        if (call.groupId != groupId) throw ApiFailure(HttpStatus.NOT_FOUND, "no such call")
        return call
    }

    private companion object {
        const val START_GRACE_MS = 45_000L
    }
}
