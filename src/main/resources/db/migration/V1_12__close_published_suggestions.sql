-- Publishing a suggested album from its own page used to leave the member's suggestion open, and rejecting it later
-- deleted the published album. An album stops being a suggestion only by being published, so an open suggestion of an
-- album that is published, or no longer suggested, was accepted.
UPDATE album_suggestion s
    JOIN album a ON a.id = s.album_id
SET s.status     = 'ACCEPTED',
    s.handled_at = UTC_TIMESTAMP(6)
WHERE s.status = 'OPEN'
  AND (a.visibility <> 'UNPUBLISHED' OR a.suggested_by IS NULL);
