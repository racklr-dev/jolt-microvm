;; jolt.guest-env-test — the deftest proof for jolt.microvm.guest-env/guest-login-env.
(ns jolt.guest-env-test
  (:require [jolt.microvm.guest-env :as guest-env]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest guest-login-env-exports-path-only
  (is (= "export PATH=/nix/store/abc/bin${PATH:+:$PATH}\n"
         (guest-env/guest-login-env "/nix/store/abc/bin"))))

(deftest guest-login-env-omits-ld-library-path
  (is (not (str/includes? (guest-env/guest-login-env "/nix/store/abc/bin")
                          "LD_LIBRARY_PATH"))))

(deftest guest-login-env-preserves-path
  (is (str/starts-with? (guest-env/guest-login-env "/x/y:z") "export PATH=/x/y:z")))
