;; jolt.bdd.check — run the writ laws (@covered-by-writ) and the
;; clojure.test vars (@covered-by-test) a .feature names. Exits non-zero on
;; any law or test failure, mirroring faraday's faraday.bdd.check.
(ns jolt.bdd.check
  (:require [jolt.gherkin.check :as check]))

(defn -main [& [dir]]
  (let [{:keys [writ test]} (check/check! (or dir "spec"))
        writ-ok? (every? (fn [[_ r]] (:ok r)) writ)
        test-ok? (every? (fn [[_ s]] (zero? (+ (:fail s 0) (:error s 0)))) test)]
    (doseq [[ns r] writ]
      (println (str "writ " ns " " (if (:ok r) "ok" "FAIL")))
      (when-not (:ok r)
        (println "  " (:message r))))
    (doseq [[v s] test]
      (println (str "test " v " " (if (zero? (+ (:fail s 0) (:error s 0))) "ok" "FAIL"))))
    (when-not (and writ-ok? test-ok?)
      (System/exit 1))
    nil))
