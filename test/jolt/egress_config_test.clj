;; jolt.egress-config-test — deftests for jolt.tapmasq.config (the pure egress
;; config the live /allow depends on).
(ns jolt.egress-config-test
  (:require [jolt.tapmasq.config :as cfg]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def opts {:interface "tap0" :subnet-cidr "10.0.0.1/24"
           :range-start "10.0.0.10" :range-end "10.0.0.50"
           :dns "10.0.0.1" :upstream "1.1.1.1"})

(deftest allow-list-forwards-and-sinkholes
  (let [c (cfg/dnsmasq-config (assoc opts :allow-domains ["example.com" "iana.org"]))]
    (is (str/includes? c "server=/example.com/1.1.1.1"))
    (is (str/includes? c "server=/iana.org/1.1.1.1"))
    (is (str/includes? c "address=/#/0.0.0.0"))
    (is (not (str/includes? c "server=1.1.1.1\n")))))

(deftest empty-allow-list-forwards-everything
  (let [c (cfg/dnsmasq-config (assoc opts :allow-domains []))]
    (is (str/includes? c "server=1.1.1.1"))
    (is (not (str/includes? c "address=/#/0.0.0.0")))))

(deftest allow-domain-set-adds-and-dedupes
  (is (= ["a" "b"] (cfg/allow-domain-set ["a"] "b")))
  (is (= ["a" "b"] (cfg/allow-domain-set ["a" "b"] "b"))))

(def summary (clojure.test/run-tests 'jolt.egress-config-test))
(println "egress_config_test:" (if (zero? (+ (:fail summary) (:error summary))) "OK" "FAIL"))
(when-not (zero? (+ (:fail summary) (:error summary))) (System/exit 1))
