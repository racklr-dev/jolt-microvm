;; jolt.teardown-test — the deftest proof for jolt.microvm.teardown/escalation-phase.
(ns jolt.teardown-test
  (:require [jolt.microvm.teardown :as t]
            [clojure.test :refer [deftest is]]))

(deftest escalation-starts-graceful
  (is (= :graceful (t/escalation-phase 0 2000 200))))

(deftest escalation-reaches-sigkill
  (is (= :sigterm (t/escalation-phase 2000 2000 200)))
  (is (= :sigkill (t/escalation-phase 2200 2000 200)))
  (is (= :sigkill (t/escalation-phase 99999 2000 200))))
