;; jolt.teardown-spec — the writ spec for jolt.microvm.teardown. States the
;; escalation policy: a VM teardown moves :graceful -> :sigterm -> :sigkill on
;; a bounded schedule, never blocking forever on a graceful poweroff.
(ns jolt.teardown-spec
  (:require [jolt.microvm.teardown :as t]
            [writ.spec :refer [spec ann refine law graph]]))

(spec jolt.microvm.teardown {:require :tested})

(ann escalation-phase [Int Int Int -> Keyword])

(refine Phase [p Keyword] (or (= p :graceful) (= p :sigterm) (= p :sigkill)))

(graph escalation-phase
  {:states {:elapsed Int, :phase Phase}
   :edges  {:elapsed {[escalation-phase Int Int] #{:phase}}}})

(defn rank [p] (case p :graceful 0 :sigterm 1 :sigkill 2))

;; teardown starts graceful
(law starts-graceful
  (= :graceful (t/escalation-phase 0 100 50)))

;; it escalates to sigterm at the grace boundary and sigkill at the deadline
(law escalates-at-boundaries
  (and (= :sigterm (t/escalation-phase 100 100 50))
       (= :sigkill (t/escalation-phase 150 100 50))))

;; a large elapsed always lands at sigkill (teardown is bounded)
(law always-reaches-sigkill
  (= :sigkill (t/escalation-phase 1000000 100 50)))

;; the phase never regresses as elapsed grows
(law never-regresses
  (forall [e Int]
    (<= (rank (t/escalation-phase e 100 50))
        (rank (t/escalation-phase (+ e 1) 100 50)))))
