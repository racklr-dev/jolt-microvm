@covered-by jolt.microvm.nix-paths
Feature: The nix devShell resolves without nix on PATH
  The nix binary must be found via the standard profile locations, not just
  PATH, so a faraday process launched from a shell that has not sourced
  ~/.nix-profile still layers the devShell (else the guest's non-builtin
  binaries exit 126/127).

    @covered-by jolt.microvm.nix-paths/nix-candidates
    @covered-by-writ jolt.nix-spec
    @covered-by-test jolt.nix-test/nix-candidates-order
  Scenario: the user profile is the most-specific candidate, first
    Given a fresh context
    Then the nix candidate for home /home/jm is first at /home/jm/.nix-profile/bin/nix

    @covered-by jolt.microvm.nix-paths/nix-candidates
    @covered-by-writ jolt.nix-spec
    @covered-by-test jolt.nix-test/nix-candidates-order
  Scenario: the system default profile is the last fallback
    Given a fresh context
    Then the nix candidate for home /home/jm is last at /nix/var/nix/profiles/default/bin/nix
