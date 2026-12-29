-- An unpublished album that was for participants, or got photos from one that is: it is left out of bulk publishing, and
-- publishing it for more people asks first. Set by the application from now on.
ALTER TABLE album
    ADD COLUMN participants_only BOOLEAN NOT NULL DEFAULT FALSE AFTER visibility;
