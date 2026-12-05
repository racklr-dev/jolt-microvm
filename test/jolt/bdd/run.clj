;; jolt.bdd.run — run the Gherkin spec against jolt.bdd.steps.
(ns jolt.bdd.run
  (:require [jolt.gherkin :as g]
            [jolt.bdd.steps :as steps]))

(defn -main [& [dir]]
  (let [counts (g/run! steps/defs (or dir "spec"))]
    (when (pos? (+ (:fail counts 0) (:undefined counts 0)))
      (System/exit 1))
    nil))
