;; Guest networking: one TAP + dnsmasq per VM on its own /24 subnet, with
;; optional DNS-gated egress via nftables/NAT. The sequence counter is a
;; locked host file so separate jolt processes multiplex. Also the TCP-port
;; wait used before SSH/daemon connect.
(ns jolt.microvm.net
  (:require [jolt.tapmasq :as masq]
            [clojure.java.shell :as shell]
            [clojure.string :as str])
  (:import [java.net Socket InetSocketAddress]))

(def ^:private net-lock (Object.))

(defn- next-net-seq!
  "The next host-wide VM network sequence: tap jolt<N>, subnet 10.44.<N>.0/24,
  dnsmasq-<N>. Backed by a locked counter file in the host tmp dir so separate
  jolt processes multiplex instead of colliding on jolt1 / 10.44.1.x."
  []
  (let [f (java.io.File. (str (System/getProperty "java.io.tmpdir") "/jolt-microvm-net-seq"))
        lock-dir (java.io.File. (str f ".lock"))]
    (.mkdirs (.getParentFile lock-dir))
    (loop []
      (let [created? (try (java.nio.file.Files/createDirectory (.toPath lock-dir))
                          true
                          (catch Exception _ false))]
        (cond
          created?
          (try
            (let [cur (try (Long/parseLong (str/trim (slurp (str f))))
                           (catch Exception _ 0))
                  next (inc cur)]
              (spit (str f) (str next))
              next)
            (finally (java.nio.file.Files/deleteIfExists (.toPath lock-dir))))

          :else
          (do (Thread/sleep 50) (recur)))))))

(defn- mac-bytes [seq]
  (byte-array [2 0 0 0 0 (mod seq 255)]))

(defn- mac-str [seq]
  (format "02:00:00:00:00:%02x" (mod seq 255)))

(defn- egress-iface
  "The host interface that reaches the internet (e.g. enp1s0)."
  []
  (-> (shell/sh "sh" "-c"
                "ip route get 1.1.1.1 | awk '{for(i=1;i<=NF;i++) if($i==\"dev\"){print $(i+1); exit}}'")
      :out str/trim))

(defn- pid-alive?
  "True when a process with this pid still exists on the host (/proc/<pid>)."
  [pid]
  (boolean
   (and pid
        (try
          (let [n (Long/parseLong (str pid))]
            (and (pos? n) (.exists (java.io.File. (str "/proc/" n)))))
          (catch Exception _ false)))))

(defn- reap-orphans!
  "Clean up dnsmasq + TAP left behind by a prior start! whose stop! never ran
  (SIGKILL/Ctrl-C/crash). Every boot writes dnsmasq-<N>.pid; a pid whose
  process is gone means an orphaned DHCP server and tap jolt<N>. Remove the
  dnsmasq files and the tap so the subnet/seq space and tap don't leak, and a
  fresh boot gets a clean network. Cheap and idempotent; leaves live VMs
  (alive pids) alone."
  [cache-dir]
  (when-let [dir (java.io.File. cache-dir)]
    (when (.isDirectory dir)
      (doseq [f (.listFiles dir)
              :let [nm (.getName f)]
              :when (and (str/starts-with? nm "dnsmasq-")
                         (str/ends-with? nm ".pid"))]
        (let [seq (second (re-matches #"dnsmasq-(\d+)\.pid" nm))
              pid (try (some-> (slurp (str f)) str/trim not-empty)
                       (catch Exception _ nil))]
          (when (and seq (not (pid-alive? pid)))
            (doseq [ext ["conf" "pid" "leases" "log"]]
              (let [g (java.io.File. (str cache-dir "/dnsmasq-" seq "." ext))]
                (when (.exists g) (try (.delete g) (catch Exception _ nil)))))
            (masq/tap-delete! (str "jolt" seq)))))))
  :reaped)

(defn net-up! [cache-dir & {:keys [egress]}]
  "Create one VM's own TAP + dnsmasq on its own /24 subnet (10.44.<n>.1/24),
  so concurrent start! calls multiplex without fighting over a shared device.
  When :egress carries :allow-domains, also wire DNS domain-gating (dnsmasq),
  default-deny nftables (:allow-ports, default [80 443]) and NAT masquerade.
  Returns {:tap :mac-str :mac-bytes :lease-file :pid-file} plus teardown keys."
  (locking net-lock
    (let [_ (reap-orphans! cache-dir)
          seq (next-net-seq!)
          oct (mod seq 256)
          tap (str "jolt" seq)
          host-ip (format "10.44.%d.1" oct)
          host-cidr (str host-ip "/24")
          subnet (format "10.44.%d.0/24" oct)
          config-file (str cache-dir "/dnsmasq-" seq ".conf")
          pid-file (str cache-dir "/dnsmasq-" seq ".pid")
          lease-file (str cache-dir "/dnsmasq-" seq ".leases")
          log-file (str cache-dir "/dnsmasq-" seq ".log")
          rules-file (str cache-dir "/nft-" seq ".rules")
          allow-domains (not-empty (:allow-domains egress))
          iface (or (:egress-iface egress) (egress-iface))]
      (.mkdirs (java.io.File. cache-dir))
      (masq/tap-create! tap)
      (masq/tap-ip! tap host-cidr)
      (spit config-file (masq/dnsmasq-config {:interface tap :subnet-cidr host-cidr
                                             :range-start (format "10.44.%d.10" oct)
                                             :range-end (format "10.44.%d.100" oct)
                                             :dns host-ip
                                             :upstream (or (:upstream egress) "1.1.1.1")
                                             :allow-domains allow-domains}))
      (masq/dnsmasq-start! {:config-file config-file :pid-file pid-file
                           :lease-file lease-file :log-file log-file})
      (when allow-domains
        (masq/ip-forward! true)
        (masq/nftables-apply! {:table (str "jolt" seq) :subnet subnet :dns host-ip
                              :allow-cidrs (:allow-cidrs egress)
                              :allow-ports (or (:allow-ports egress) [80 443])
                              :rules-file rules-file})
        (masq/nat-enable! subnet iface))
      {:tap tap :mac-str (mac-str seq) :mac-bytes (mac-bytes seq)
       :lease-file lease-file :pid-file pid-file :log-file log-file
       ;; full live-edit state: egress-allow! regenerates dnsmasq + nftables
       ;; from these when a HITL request adds a domain/port
       :seq seq :interface tap :subnet-cidr host-cidr :subnet subnet
       :range-start (format "10.44.%d.10" seq)
       :range-end (format "10.44.%d.100" seq)
       :dns host-ip :upstream (or (:upstream egress) "1.1.1.1")
       :config-file config-file :rules-file rules-file
       :table (str "jolt" seq) :egress-iface iface
       :allow-domains (vec (or allow-domains []))
       :allow-ports (vec (or (:allow-ports egress) [80 443]))
       :allow-cidrs (vec (:allow-cidrs egress))})))

(defn net-down! [net]
  "Tear down one VM's TAP + dnsmasq (+ nftables/NAT when egress was wired)."
  (masq/dnsmasq-stop! (:pid-file net))
  (masq/tap-delete! (:tap net))
  (when (:table net)
    (masq/nftables-clear! (:table net))
    (masq/nat-disable! (:subnet net) (:egress-iface net)))
  :stopped)

(defn wait-for-tcp! [host port timeout-ms]
  (let [start (System/currentTimeMillis)]
    (loop []
      (let [ok? (try
                  (let [s (Socket.)]
                    (try
                      (.connect s (InetSocketAddress. host port) 500)
                      true
                      (finally (.close s))))
                  (catch Exception _ false))]
        (cond
          ok? :ok
          (> (- (System/currentTimeMillis) start) timeout-ms)
          (throw (ex-info "timed out waiting for port" {:host host :port port}))
          :else (do (Thread/sleep 50) (recur)))))))
