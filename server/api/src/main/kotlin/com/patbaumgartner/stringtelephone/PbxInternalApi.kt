package com.patbaumgartner.stringtelephone

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.security.MessageDigest

/** Private Asterisk-only authorization boundary; not part of the Android API. */
@RestController
class PbxInternalApi(
    private val properties: PbxProperties,
    private val groupCalls: GroupCallService,
) {
    @GetMapping("/internal/pbx/conference-access")
    fun conferenceAccess(
        @RequestHeader("X-StringTelephone-PBX-Key") key: String?,
        @RequestParam bridgeId: String,
        @RequestParam username: String,
    ): ResponseEntity<String> {
        if (!validKey(key)) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        return ResponseEntity.ok(if (groupCalls.conferenceAccess(bridgeId, username)) "1" else "0")
    }

    private fun validKey(key: String?): Boolean = key != null && MessageDigest.isEqual(
        properties.password.toByteArray(Charsets.UTF_8),
        key.toByteArray(Charsets.UTF_8),
    )
}
