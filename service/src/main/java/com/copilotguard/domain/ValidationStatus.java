package com.copilotguard.domain;

public enum ValidationStatus {
    PENDING,
    COMPILE_FAIL,
    TEST_FAIL,
    FLAKY,
    /** Passed, but asserts nothing or never runs the changed code. */
    VACUOUS,
    PASSING
}
