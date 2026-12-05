@covered-by jolt.microvm.spawn-cmd
Feature: The runner is spawned session-isolated
  The runner runs in its own session (setsid) so a foreground Ctrl-C delivers
  SIGINT to the parent only; the parent's shutdown hook tears the VM down
  cleanly instead of racing the runner's own signal handling.

    @covered-by jolt.microvm.spawn-cmd/runner-argv
    @covered-by-writ jolt.spawn-cmd-spec
    @covered-by-test jolt.spawn-cmd-test/runner-argv-is-session-isolated
  Scenario: the runner argv starts with setsid
    Given a fresh context
    Then the runner argv starts with setsid
