;; jolt.bdd.steps — Gherkin step definitions (regex -> fn) for
;; jolt-microvm's spec, mirroring faraday's faraday.bdd.steps.
(ns jolt.bdd.steps
  (:require [clojure.string :as str]
            [jolt.microvm.nofile :as n]
            [jolt.microvm.guest-env :as guest-env]
            [jolt.microvm.nix-paths :as nix-paths]
            [jolt.microvm.teardown :as t]
            [jolt.microvm.spawn-cmd :as sc]
            [jolt.gherkin :as g]))

(def pending! g/pending!)
(def assert! g/assert!)

(def ^:private raw-defs
  [[#"^Given a fresh context$" (fn [] true)]
   [#"^Then the fd limit for (.+) MiB stays in the (.+) to (.+) band$"
    (fn [mib lo hi]
      (let [limit (n/nofile-limit (Long/parseLong mib))]
        (assert! (<= (Long/parseLong lo) limit (Long/parseLong hi))
                 (str "fd limit " limit " out of band"))))]
   [#"^Then the fd limit for (.+) MiB is (.+)$"
    (fn [mib want]
      (assert! (= (Long/parseLong want) (n/nofile-limit (Long/parseLong mib)))
               (str "fd limit mismatch")))]
   [#"^Then teardown at (.+) ms is (.+)$"
    (fn [ms phase]
      (assert! (= (keyword phase) (t/escalation-phase (Long/parseLong ms) 2000 200))
               (str "teardown phase mismatch")))]
   [#"^Then the runner argv starts with setsid$"
    (fn []
      (assert! (= "setsid" (first (sc/runner-argv "/usr/bin/jolt" [] "{}")))
               "runner argv does not start with setsid"))]
   [#"^Then the nix candidate for home (.+) is (first|last) at (.+)$"
    (fn [home pos path]
      (let [cands (nix-paths/nix-candidates home)
            got (case pos "first" (first cands) "last" (last cands))]
        (assert! (= path got)
                 (str "nix candidate mismatch: " got))))]
   [#"^Then the guest login env for (.+) omits LD_LIBRARY_PATH$"
    (fn [path]
      (assert! (not (str/includes? (guest-env/guest-login-env path) "LD_LIBRARY_PATH"))
               (str "guest login env leaked LD_LIBRARY_PATH: " (guest-env/guest-login-env path))))]])

(defn- any-kw [s]
  (str/replace s #"^\^(Given|When|Then) " "^(?:Given|When|Then|And) "))

(def defs
  (mapv (fn [[pat f]] [(re-pattern (any-kw (str pat))) f]) raw-defs))
