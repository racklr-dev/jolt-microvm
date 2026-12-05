@covered-by jolt.microvm.nofile
Feature: The runner fd limit scales with guest memory
  libkrun's virtio-fs passthrough keeps one O_PATH fd per inode the guest
  caches, and the guest inode cache is ~1 inode/KiB of RAM, so the runner's
  nofile limit must scale with guest memory (2 fds/KiB, min 65536, cap
  524288) or a nix-store-heavy guest dies with EMFILE (faraday #509b7cac).

    @covered-by jolt.microvm.nofile/nofile-limit
    @covered-by-writ jolt.nofile-spec
    @covered-by-test jolt.nofile-test/nofile-limit-stays-in-band
  Scenario: the limit stays within the 65536 to 524288 band
    Given a fresh context
    Then the fd limit for 512 MiB stays in the 65536 to 524288 band

    @covered-by jolt.microvm.nofile/nofile-limit
    @covered-by-writ jolt.nofile-spec
    @covered-by-test jolt.nofile-test/nofile-limit-hits-floor-and-cap
  Scenario: the limit hits the floor and cap exactly
    Given a fresh context
    Then the fd limit for 32 MiB is 65536
    And the fd limit for 256 MiB is 524288
