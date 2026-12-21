;; jolt.bdd.steps — Gherkin step definitions (regex -> fn) for
;; jolt-microvm's spec, mirroring faraday's faraday.bdd.steps.
(ns jolt.bdd.steps
  (:require [clojure.string :as str]
            [jolt.microvm.nofile :as n]
            [jolt.microvm.guest-env :as guest-env]
            [jolt.microvm.dev-env :as dev-env]
            [jolt.tapmasq.config :as cfg]
            [jolt.microvm.nix-paths :as nix-paths]
            [jolt.microvm.teardown :as t]
            [jolt.microvm.spawn-cmd :as sc]
            [tbd :as g]))

(def pending! g/pending!)
(def assert! g/assert!)

(def ^:private fixture
  (str "PATH='/nix/store/x/bin:/bin'\n"
       "export PATH\n"
       "export builder=/nix/store/bash\n"
       "export out=/home/jm/proj/outputs/out\n"
       "export LD_LIBRARY_PATH=/nix/store/glibc/lib\n"
       "shellHook='export JOLT_CEDAR_LIB=/nix/store/cedar/lib/libcedar_policy.so\n"
       "export LD_LIBRARY_PATH=/nix/store/glibc/lib\n"
       "echo ready'\n"
       "export shellHook"))

(def ^:private no-hook
  (str "PATH='/nix/store/x/bin:/bin'\n"
       "export PATH\n"))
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
      (assert! (= "setsid" (first (sc/runner-argv ["setsid"] "/usr/bin/jolt" [] "{}")))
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
               (str "guest login env leaked LD_LIBRARY_PATH: " (guest-env/guest-login-env path))))]
   [#"^Then the guest env of a devShell script carries only (.+)$"
    (fn [name]
      (let [got (vec (map first (dev-env/script-exports fixture)))]
        (assert! (= [name] got)
                 (str "guest env was " got))))]
   [#"^Then a script with no shellHook yields no guest env$"
    (fn []
      (assert! (empty? (dev-env/script-exports no-hook))
               "a script with no shellHook produced a guest env"))]
   [#"^Then the export line for a value with a quote is quoted and an expansion is bare$"
    (fn []
      (assert! (= ["export A='it'\\''s'" "export B=/x${A:+:$A}"]
                  (dev-env/export-lines [["A" "it's"] ["B" "/x${A:+:$A}"]]))
               "export lines did not escape the apostrophe or leave the expansion bare"))]
   [#"^Then the dnsmasq config for (.+) forwards it and sinkholes the rest$"
    (fn [domain]
      (let [c (cfg/dnsmasq-config {:interface "tap0" :subnet-cidr "10.0.0.1/24"
                                   :range-start "10.0.0.10" :range-end "10.0.0.50"
                                   :dns "10.0.0.1" :upstream "1.1.1.1"
                                   :allow-domains [domain]})]
        (assert! (and (str/includes? c (str "server=/" domain "/1.1.1.1"))
                      (str/includes? c "address=/#/0.0.0.0"))
                 "egress config did not forward the domain or sinkhole the rest")))]])

(defn- any-kw [s]
  (str/replace s #"^\^(Given|When|Then) " "^(?:Given|When|Then|And) "))

(def defs
  (mapv (fn [[pat f]] [(re-pattern (any-kw (str pat))) f]) raw-defs))
