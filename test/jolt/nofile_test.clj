;; jolt.nofile-test — the deftest proof for jolt.microvm.nofile/nofile-limit.
(ns jolt.nofile-test
  (:require [jolt.microvm.nofile :as n]
            [clojure.test :refer [deftest is]]))

(deftest nofile-limit-stays-in-band
  (is (<= 65536 (n/nofile-limit 0) 524288))
  (is (<= 65536 (n/nofile-limit 512) 524288))
  (is (<= 65536 (n/nofile-limit 2048) 524288)))

(deftest nofile-limit-hits-floor-and-cap
  (is (= 65536 (n/nofile-limit 32)))
  (is (= 524288 (n/nofile-limit 256)))
  (is (= 524288 (n/nofile-limit 512)))) ; 512 MiB -> 1048576, capped at 524288

(deftest nofile-limit-defaults-to-512-mib
  (is (= (n/nofile-limit 512) (n/nofile-limit nil))))
