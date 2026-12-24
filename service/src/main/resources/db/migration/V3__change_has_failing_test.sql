-- True when a generated test for the same change fails. It does not say that the comment is right.
ALTER TABLE review_comment
    ADD COLUMN change_has_failing_test BOOLEAN NOT NULL DEFAULT FALSE;
