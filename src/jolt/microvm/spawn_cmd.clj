;; jolt.microvm.spawn-cmd — the pure half of runner spawn: assemble the
;; runner's argv. setsid goes first so the runner runs in its own session /
;; process group: a foreground Ctrl-C then delivers SIGINT to the parent only,
;; and the parent's shutdown hook tears the VM down cleanly instead of racing
;; the runner's own signal handling. Pure, so writ can check it.
(ns jolt.microvm.spawn-cmd)

(defn runner-argv
  "The runner process argv: [setsid, ...prlimit-sizing, jolt-bin, run, -m,
  jolt.microvm.runner, config-json]. prlimit-argv may be nil (non-Linux / no
  prlimit); concat skips it."
  [session-prefix jolt-bin prlimit-argv config-json]
  (vec (concat session-prefix prlimit-argv
               [jolt-bin "run" "-m" "jolt.microvm.runner" config-json])))
