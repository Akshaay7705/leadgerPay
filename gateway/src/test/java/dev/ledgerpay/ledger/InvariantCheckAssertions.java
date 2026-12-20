package dev.ledgerpay.ledger;

import dev.ledgerpay.ledger.InvariantService.InvariantCheck;
import dev.ledgerpay.ledger.InvariantService.InvariantReport;

import static org.assertj.core.api.Assertions.assertThat;

public final class InvariantCheckAssertions {

    private InvariantCheckAssertions() {
    }

    public static void assertPassed(InvariantService invariantService) {
        InvariantReport report = invariantService.check();
        assertThat(report.passed())
                .as("all invariant checks should pass: %s", report.checks())
                .isTrue();
        for (InvariantCheck check : report.checks()) {
            assertThat(check.passed())
                    .as("invariant %s", check.name())
                    .isTrue();
        }
    }
}
