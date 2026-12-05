;; jolt.microvm.teardown — the pure escalation policy for VM shutdown. stop!
;; must tear the VM down on a bounded schedule (graceful guest poweroff, then
;; SIGTERM to the runner, then SIGKILL) so a Ctrl-C/SIGTERM never blocks the
;; terminal forever on a graceful poweroff. Pure, so writ can check it.
(ns jolt.microvm.teardown)

(defn escalation-phase
  "Given elapsed-ms since teardown began and the grace/term budgets, return the
  phase: :graceful (try a clean guest poweroff), :sigterm (destroy the runner),
  or :sigkill (destroyForcibly). Always reaches :sigkill once elapsed >= grace
  + term, so teardown is bounded."
  [elapsed-ms grace-ms term-ms]
  (cond
    (< elapsed-ms grace-ms) :graceful
    (< elapsed-ms (+ grace-ms term-ms)) :sigterm
    :else :sigkill))
