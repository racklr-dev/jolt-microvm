;; jolt.guest-env-spec — the writ spec for jolt.microvm.guest-env/guest-login-env:
;; the /etc/profile.d export baked into the guest for login shells. Pins the
;; invariant that ONLY PATH is exported — never LD_LIBRARY_PATH, whose nix glibc
;; paths would make musl guest binaries (curl/git/ssh) fail to relocate.
(ns jolt.guest-env-spec
  (:require [jolt.microvm.guest-env :as guest-env]
            [clojure.string :as str]
            [writ.spec :refer [spec ann refine law graph]]))

(spec jolt.microvm.guest-env {:require :tested})

(ann guest-login-env [String -> String])

;; a guest login-profile export: opens with `export PATH=` and never carries
;; LD_LIBRARY_PATH (a host concern)
(refine LoginEnv [s String]
  (and (str/starts-with? s "export PATH=")
       (not (str/includes? s "LD_LIBRARY_PATH"))))

(graph guest-login-env
  {:states {:path String, :script LoginEnv}
   :edges  {:path {[guest-login-env] #{:script}}}})

;; the export is exactly the devShell PATH, appended to the guest's, nothing else
(law guest-login-env-is-exact
  (forall [p String]
    (= (str "export PATH=" p "${PATH:+:$PATH}\n")
       (guest-env/guest-login-env p))))

;; concrete shape
(law guest-login-env-shape
  (= "export PATH=/nix/store/abc/bin${PATH:+:$PATH}\n"
     (guest-env/guest-login-env "/nix/store/abc/bin")))
