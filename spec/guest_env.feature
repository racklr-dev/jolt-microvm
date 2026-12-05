@covered-by jolt.microvm.guest-env
Feature: The guest login env never exports LD_LIBRARY_PATH
  The devShell's LD_LIBRARY_PATH points at nix glibc libs; baking it into the
  guest makes musl binaries (curl/git/ssh) fail to relocate (e.g.
  "__snprintf_chk: symbol not found"). The guest login profile exports PATH
  only — nix binaries are rpath-self-contained.

    @covered-by jolt.microvm.guest-env/guest-login-env
    @covered-by-writ jolt.guest-env-spec
    @covered-by-test jolt.guest-env-test/guest-login-env-exports-path-only
  Scenario: the guest login env exports PATH and omits LD_LIBRARY_PATH
    Given a fresh context
    Then the guest login env for /nix/store/abc/bin omits LD_LIBRARY_PATH
