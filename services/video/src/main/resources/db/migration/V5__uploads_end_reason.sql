-- uploads.end_reason (VID-06, FR-VM-08, E-5): set by account.suspended / account.removed, in the event's transaction;
-- the next sweeper run (60 s at most) ends the upload, with no auto-deleted notice. Its credential is deleted at once.
ALTER TABLE uploads ADD COLUMN end_reason varchar(16);

ALTER TABLE uploads ADD CONSTRAINT uploads_end_reason_ck
    CHECK (end_reason IS NULL OR end_reason IN ('VENDOR_SUSPENDED', 'VENDOR_REMOVED'));
