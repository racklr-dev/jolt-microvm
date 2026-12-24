;; jolt.platform-test — unit proofs for jolt.microvm.platform's pure-ish
;; platform facts: OS predicates, session prefix shape, ssh path
;; normalization, and which() on the running host.
(ns jolt.platform-test
  (:require [jolt.microvm.platform :as p]
            [clojure.test :refer [deftest is testing]]))

(deftest os-predicates-are-exclusive
  (is (not (and (p/windows?) (p/macos?))))
  (is (not (and (p/windows?) (p/linux?))))
  (is (not (and (p/macos?) (p/linux?))))
  (is (contains? #{:windows :macos :linux} (p/host-os))))

(deftest session-prefix-shape
  (let [pre (p/session-prefix)]
    (is (vector? pre))
    (cond
      (p/linux?) (is (or (empty? pre) (= "setsid" (first pre))))
      (p/macos?) (is (some #(clojure.string/includes? % "perl") pre) (str "macOS prefix: " pre))
      :else (is (empty? pre)))))

(deftest ssh-path-normalizes-windows-separators
  ;; normalization only happens on Windows; posix paths keep backslashes legal
  (if (p/windows?)
    (is (= "C:/tmp/x" (p/ssh-path "C:\\tmp\\x")))
    (is (= "C:\\tmp\\x" (p/ssh-path "C:\\tmp\\x")))))

(deftest which-finds-a-real-binary
  (is (some? (p/which (if (p/windows?) "cmd" "sh")))))

(deftest session-prefix-uses-setsid-on-linux
  (when (and (p/linux?) (p/which "setsid"))
    (is (= ["setsid"] (p/session-prefix)))))

(deftest lib-path-key-per-os
  (is (= (cond (p/windows?) "PATH" (p/macos?) "DYLD_FALLBACK_LIBRARY_PATH" :else "LD_LIBRARY_PATH")
         (p/lib-path-key))))
