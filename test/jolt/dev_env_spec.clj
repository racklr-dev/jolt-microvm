;; jolt.dev-env-spec — the writ spec for jolt.microvm.dev-env: the environment a
;; devShell hands to every guest exec. Pins that only the shellHook's exports
;; cross into the guest, so JOLT_CEDAR_LIB arrives while nix build scaffolding,
;; host-bound paths (out, NIX_LDFLAGS) and LD_LIBRARY_PATH do not.
(ns jolt.dev-env-spec
  (:require [jolt.microvm.dev-env :as dev-env]
            [clojure.string :as str]
            [writ.spec :refer [spec ann refine law graph]]))

(spec jolt.microvm.dev-env {:require :tested})

(ann script-exports [Script -> Exports])
(ann export-lines [Exports -> Lines])

(refine Script String)
(refine Exports (Vec (Vec String)))
(refine Lines (Vec String))

(graph {:start Script :final [Exports]})

(def fixture
  (str "PATH='/nix/store/x/bin:/bin'\n"
       "export PATH\n"
       "export builder=/nix/store/bash\n"
       "export out=/home/jm/proj/outputs/out\n"
       "export LD_LIBRARY_PATH=/nix/store/glibc/lib\n"
       "shellHook='export JOLT_CEDAR_LIB=/nix/store/cedar/lib/libcedar_policy.so\n"
       "export LD_LIBRARY_PATH=/nix/store/glibc/lib\n"
       "echo ready'\n"
       "export shellHook"))

;; the guest env is exactly the shellHook's exports: no scaffolding, no
;; host-bound out, no loader path, no PATH
(law guest-env-is-only-the-shell-hook
  (= [["JOLT_CEDAR_LIB" "/nix/store/cedar/lib/libcedar_policy.so"]]
     (dev-env/script-exports fixture)))

;; a devShell with no shellHook adds nothing
(law no-shell-hook-adds-nothing
  (empty? (dev-env/script-exports "PATH='/x'\nexport PATH\n")))

;; a value with a quote is escaped, an expansion is left bare so it still works
(law export-lines-quote-and-expand
  (= ["export A='it'\\''s'" "export B=/x${A:+:$A}"]
     (dev-env/export-lines [["A" "it's"] ["B" "/x${A:+:$A}"]])))

;; every line export-lines produces is an export statement
(law export-lines-are-export-statements
  (forall [pairs (Vec (Vec String))]
    (every? (fn [l] (str/starts-with? l "export "))
            (dev-env/export-lines pairs))))
