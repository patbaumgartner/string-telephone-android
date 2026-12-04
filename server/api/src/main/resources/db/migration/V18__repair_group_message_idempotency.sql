-- V14 added pairwise/group partial unique indexes but could not remove this
-- table-level V1 constraint through DROP INDEX. Its (sender, recipient,
-- client_key) scope still conflated every group because group rows use an
-- empty recipient. Drop the actual constraint; the two V14 partial indexes
-- remain the idempotency guards for their respective conversation kinds.
ALTER TABLE messages DROP CONSTRAINT messages_sender_recipient_client_key_key;
