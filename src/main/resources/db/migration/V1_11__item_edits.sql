-- Photos edited in Spexgram (rotated, mirrored, cropped): Immich keeps the edits and makes the edited thumbnails. The
-- revision goes into the media addresses, so that a photo gets new ones, past every cache, once Immich has made them;
-- edit_pending_since is set while Immich is making them.
ALTER TABLE item
    ADD COLUMN edit_revision      INT         NOT NULL DEFAULT 0 AFTER thumbhash,
    ADD COLUMN edit_pending_since DATETIME(6) NULL AFTER edit_revision;
