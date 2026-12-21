;; jolt.spawn-cmd-spec — the writ spec for jolt.microvm.spawn-cmd. States the
;; runner-spawn invariant: setsid goes first, so the runner runs in its own
;; session/process group and a foreground Ctrl-C never delivers SIGINT to it.
(ns jolt.spawn-cmd-spec
  (:require [jolt.microvm.spawn-cmd :as sc]
            [writ.spec :refer [spec ann refine law graph]]))

(spec jolt.microvm.spawn-cmd {:require :tested})

(ann runner-argv [Bin (List String) String -> Argv])

(refine Detached [xs (List String)] (= "setsid" (first xs)))

(refine Argv Detached)
(refine Bin String)


;; the session prefix goes first: the runner is session-isolated from the parent
(law runner-is-session-isolated
  (forall [prefix (List String) bin String pv (List String) cfg String]
    (= "setsid" (first (sc/runner-argv ["setsid"] bin pv cfg)))))

;; the command assembles the prefix, then the prlimit sizing, then jolt run the runner
(law runner-runs-the-runner
  (= ["setsid" "/usr/bin/jolt" "run" "-m" "jolt.microvm.runner" "{}"]
     (sc/runner-argv ["setsid"] "/usr/bin/jolt" [] "{}")))
