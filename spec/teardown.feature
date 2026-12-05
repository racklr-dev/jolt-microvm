@covered-by jolt.microvm.teardown
Feature: VM teardown escalates on a bounded schedule
  A Ctrl-C/SIGTERM must never block the terminal forever on a graceful guest
  poweroff. Teardown moves :graceful (clean poweroff) -> :sigterm (destroy the
  runner) -> :sigkill (destroyForcibly) on a bounded schedule, so it always
  finishes.

    @covered-by jolt.microvm.teardown/escalation-phase
    @covered-by-writ jolt.teardown-spec
    @covered-by-test jolt.teardown-test/escalation-starts-graceful
  Scenario: teardown starts graceful and reaches sigkill
    Given a fresh context
    Then teardown at 0 ms is graceful
    And teardown at 2200 ms is sigkill
