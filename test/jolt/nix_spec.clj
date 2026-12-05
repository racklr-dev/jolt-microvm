;; jolt.nix-spec — the writ spec for jolt.microvm.nix-paths/nix-candidates: the
;; standard nix binary locations (user ~/.nix-profile, then the system default
;; profile) so a faraday process launched without nix on PATH still resolves
;; the devShell. Pins the order so a dropped/empty fallback can't regress.
(ns jolt.nix-spec
  (:require [jolt.microvm.nix-paths :as nix-paths]
            [writ.spec :refer [spec ann law graph]]))

(spec jolt.microvm.nix-paths {:require :tested})

(ann nix-candidates [String -> (List String)])

(graph nix-candidates
  {:states {:home String, :paths (List String)}
   :edges  {:home {[nix-candidates] #{:paths}}}})

;; the user's ~/.nix-profile is always the most-specific candidate, first
(law nix-candidates-user-profile-first
  (forall [home String]
    (= (str home "/.nix-profile/bin/nix")
       (first (nix-paths/nix-candidates home)))))

;; the system default profile is always the last fallback
(law nix-candidates-system-profile-last
  (forall [home String]
    (= "/nix/var/nix/profiles/default/bin/nix"
       (last (nix-paths/nix-candidates home)))))
