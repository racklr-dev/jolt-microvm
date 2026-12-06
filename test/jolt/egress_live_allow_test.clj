;; Egress live /allow e2e: boot a default-deny VM, then vm/add-egress! a new
;; domain and prove it resolves (it was sinkholed before). The regression test
;; for /allow's reload: before the fix, the SIGHUP reload left the new domain
;; sinkholed at 0.0.0.0; after, the dnsmasq restart applies the new allow-list.
;; Run (privileged, on a KVM host):
;;   sudo -u jm --preserve-env ~/.local/bin/jolt run test/jolt/egress_live_allow_test.clj
(ns jolt.test.egress-live-allow
  (:require [jolt.microvm :as vm]
            [clojure.string :as str]))

(def workspace "/tmp/jolt-egress-live-allow-ws")
(.mkdirs (java.io.File. workspace))

(def v (vm/start! {:image "alpine:3.20"
                   :workspace workspace
                   :egress {:allow-domains ["example.com"]
                            :allow-ports [80 443]
                            :upstream "1.1.1.1"}
                   :cpus 2 :memory-mib 768
                   :project-dir (System/getProperty "user.dir")}))

(defn nslookup [domain]
  (str/trim (:stdout (vm/exec v (str "nslookup " domain " 2>&1")))))

(try
  (assert (str/includes? (nslookup "example.com") "Name:")
          "example.com should resolve at boot")
  (assert (str/includes? (nslookup "iana.org") "0.0.0.0")
          "iana.org should be sinkholed before /allow")

  ;; the regression: /allow iana.org must make it resolve, not stay sinkholed
  (vm/add-egress! v {:domain "iana.org" :port 443})
  (let [out (nslookup "iana.org")]
    (assert (str/includes? out "Name:") (str "iana.org should resolve after /allow, got: " out))
    (assert (not (str/includes? out "0.0.0.0"))
            (str "iana.org must not sinkhole after /allow: " out)))

  (println "jolt-microvm egress live-allow: /allow makes the new domain resolve OK")
  (finally (vm/stop! v)))
