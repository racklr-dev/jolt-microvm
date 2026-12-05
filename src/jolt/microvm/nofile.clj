;; jolt.microvm.nofile — the pure sizing formula for the runner's host-side
;; fd limit. libkrun's virtio-fs passthrough keeps one O_PATH fd per inode the
;; guest caches (needed for race-free openat), and the guest's inode cache is
;; bounded by guest RAM (~1 inode per KiB), so a nix-store-heavy guest can hold
;; hundreds of thousands of inodes. The runner's nofile limit must therefore
;; scale with guest memory (2 fds/KiB, min 65536, cap 524288) — the old fixed
;; 65536 was exactly the faraday #509b7cac EMFILE failure. Kept pure (no interop)
;; so writ can check the formula.
(ns jolt.microvm.nofile)

(def ^:const fds-per-mib 2048) ; 2 fds/KiB * 1024 KiB/MiB
(def ^:const min-limit 65536)
(def ^:const cap-limit 524288)

(defn nofile-limit
  "The runner's host-side fd soft+hard limit for a guest with memory-mib MiB of
  RAM (default 512 MiB). Returns an integer in [65536, 524288]."
  [memory-mib]
  (min (max min-limit (* (or memory-mib 512) fds-per-mib)) cap-limit))
