;; jolt.nix-test — the deftest proof for jolt.microvm.nix-paths/nix-candidates.
(ns jolt.nix-test
  (:require [jolt.microvm.nix-paths :as nix-paths]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest nix-candidates-order
  (is (= "/home/jm/.nix-profile/bin/nix"
         (first (nix-paths/nix-candidates "/home/jm"))))
  (is (= "/nix/var/nix/profiles/default/bin/nix"
         (last (nix-paths/nix-candidates "/home/jm")))))

(deftest nix-candidates-track-home
  (is (= "/x/.nix-profile/bin/nix"
         (first (nix-paths/nix-candidates "/x")))))

(deftest nix-candidates-are-absolute
  (is (every? #(str/starts-with? % "/")
              (nix-paths/nix-candidates "/home/jm"))))
