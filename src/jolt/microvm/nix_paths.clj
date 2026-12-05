;; jolt.microvm.nix-paths — the pure half of nix binary resolution: the
;; standard candidate paths. Kept pure (no interop) so writ can check the order;
;; nix.clj's find-nix does the filesystem/PATH resolution over these.
(ns jolt.microvm.nix-paths)

(defn nix-candidates
  "Candidate absolute paths for the nix binary, most-specific first: the
  user's ~/.nix-profile, then the system default profile. Pure so writ can
  check it."
  [home]
  [(str home "/.nix-profile/bin/nix")
   "/nix/var/nix/profiles/default/bin/nix"])
