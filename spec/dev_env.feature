@covered-by jolt.microvm.dev-env
Feature: A guest exec carries the devShell's exports, not nix build scaffolding
  A print-dev-env script exports dozens of names, but almost all of them are nix
  build scaffolding (builder, out, phases) or host-bound values (out is a host
  path), plus an LD_LIBRARY_PATH that musl guest binaries cannot relocate
  against and a PATH that exec builds itself. The variables a devShell means a
  child process to inherit live in its shellHook. exec exports only those, so
  JOLT_CEDAR_LIB reaches the guest without dragging host paths in.

    @covered-by jolt.microvm.dev-env/script-exports
    @covered-by-writ jolt.dev-env-spec
    @covered-by-test jolt.dev-env-test/script-exports-takes-only-the-shell-hook
  Scenario: the guest env is the shellHook's exports and nothing else
    Given a fresh context
    Then the guest env of a devShell script carries only JOLT_CEDAR_LIB

    @covered-by jolt.microvm.dev-env/script-exports
    @covered-by-writ jolt.dev-env-spec
    @covered-by-test jolt.dev-env-test/script-exports-without-a-shell-hook
  Scenario: a devShell with no shellHook adds nothing
    Given a fresh context
    Then a script with no shellHook yields no guest env

    @covered-by jolt.microvm.dev-env/export-lines
    @covered-by-writ jolt.dev-env-spec
    @covered-by-test jolt.dev-env-test/export-lines-quote-and-expand
  Scenario: a quoted value is escaped and an expansion is left bare
    Given a fresh context
    Then the export line for a value with a quote is quoted and an expansion is bare
