;; jolt.nofile-spec — the writ spec for jolt.microvm.nofile. States what the
;; runner's fd limit must be, so writ can test it over generated guest-memory
;; sizes (the behavior half lives in spec/nofile.feature).
(ns jolt.nofile-spec
  (:require [jolt.microvm.nofile :as n]
            [writ.spec :refer [spec ann refine law graph]]))

(spec jolt.microvm.nofile {:require :tested})

(ann nofile-limit [Int -> Int])

;; a limit in the legal band [65536, 524288]
(refine Limit [x Int] (<= 65536 x 524288))

(graph nofile-limit
  {:states {:mem Int, :limit Limit}
   :edges  {:mem {[nofile-limit] #{:limit}}}})

;; the limit always lands in the [65536, 524288] band
(law limit-stays-in-band
  (forall [m Int]
    (<= 65536 (n/nofile-limit m) 524288)))

;; it hits the floor and cap exactly
(law limit-hits-floor-and-cap
  (and (= 65536 (n/nofile-limit 32))
       (= 524288 (n/nofile-limit 256))))

;; it never shrinks as guest memory grows
(law limit-is-monotonic
  (forall [m Int]
    (<= (n/nofile-limit m) (n/nofile-limit (+ m 1)))))
