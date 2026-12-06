;; jolt.egress-config-spec — the writ spec for the PURE egress config:
;; jolt.tapmasq.config/dnsmasq-config (the dnsmasq domain-gating config) and
;; allow-domain-set (adding a domain to the allow-list). Pins the contract the
;; live /allow (egress-allow!) depends on: an allow-listed domain gets a
;; server=/domain/upstream line (so it resolves), everything else is sinkholed
;; by address=/#/0.0.0.0.
(ns jolt.egress-config-spec
  (:require [jolt.tapmasq.config :as cfg]
            [clojure.string :as str]
            [writ.spec :refer [spec ann refine law graph]]))

(spec jolt.tapmasq.config {:require :tested})

(ann dnsmasq-config [Any -> String])
(ann allow-domain-set [(Vec String) String -> (Vec String)])

(refine AllowSet [v Any] (vector? v))

(graph allow-domain-set
  {:states {:domains (Vec String), :added AllowSet}
   :edges  {:domains {[allow-domain-set String] #{:added}}}})

(def opts {:interface "tap0" :subnet-cidr "10.0.0.1/24"
           :range-start "10.0.0.10" :range-end "10.0.0.50"
           :dns "10.0.0.1" :upstream "1.1.1.1"})

;; the allow-list config is exact: forward each domain upstream, sinkhole the rest
(law dnsmasq-config-is-exact
  (= (str "interface=tap0\nbind-interfaces\nexcept-interface=lo\n"
          "dhcp-range=10.0.0.10,10.0.0.50,255.255.255.0,12h\n"
          "dhcp-option=3,10.0.0.1\ndhcp-option=6,10.0.0.1\nno-resolv\n"
          "server=/example.com/1.1.1.1\naddress=/#/0.0.0.0\n")
     (cfg/dnsmasq-config (assoc opts :allow-domains ["example.com"]))))

;; two allow-listed domains each get their own server= line (concrete)
(law two-domains-get-two-server-lines
  (let [c (cfg/dnsmasq-config (assoc opts :allow-domains ["a.com" "b.org"]))]
    (and (str/includes? c "server=/a.com/1.1.1.1")
         (str/includes? c "server=/b.org/1.1.1.1"))))

;; an empty allow-list forwards everything upstream (no sinkhole)
(law empty-allow-list-has-no-sinkhole
  (not (str/includes? (cfg/dnsmasq-config (assoc opts :allow-domains []))
                      "address=/#/0.0.0.0")))

;; allow-domain-set adds a domain and dedupes, order-preserving
(law allow-domain-set-adds-and-dedupes
  (and (= ["a" "b"] (cfg/allow-domain-set ["a"] "b"))
       (= ["a" "b"] (cfg/allow-domain-set ["a" "b"] "b"))))
