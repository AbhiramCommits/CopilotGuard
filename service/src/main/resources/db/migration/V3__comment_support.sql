-- True when a generated test for the same change fails: evidence that the change has a defect.
ALTER TABLE review_comment
    ADD COLUMN supported_by_failing_test BOOLEAN NOT NULL DEFAULT FALSE;
