;; SPDX-License-Identifier: MPL-2.0
;; Copyright (c) 2025-2026 James A. Munsch and jolt-microvm contributors
;;
;; Streaming sessions into microVMs — two transports, one session API.
;;
;;   path (a) :tcp   the guest runs the jolt-exec daemon (the entrypoint of a
;;                   daemon-mode VM, or delivered into a warm VM); the host
;;                   connects over the tap network at ip:daemon-port.
;;   path (b) :vsock the same daemon behind a guest-side python3 AF_VSOCK<->TCP
;;                   bridge; the host connects through the VM's :listen? vsock
;;                   unix tunnel — libkrun binds the path on the host and
;;                   tunnels host connections into the guest's vsock listener.
;;
;; Both transports answer a jolt.exec.client session handle, so open-stream /
;; run / close! work identically: N concurrent streams multiplex over one
;; connection by stream_id. Teardown is bounded everywhere — close! closes the
;; session (which wakes the demux reader and tears every stream down
;; guest-side), then stops the bridge and daemon it delivered (bounded ssh
;; kills). The hang the raw vsock feature test showed on teardown cannot
;; recur: every host-side read/write polls a stop flag instead of blocking in
;; a foreign call (see stream.unix).
;;
;; Ownership: session! owns what it delivers (daemon, bridge); the caller owns
;; the VM. close! never stops the VM — stop! it when you are done.
(ns jolt.microvm.stream
  (:require [jolt.microvm.stream.guest :as guest]
            [jolt.microvm.stream.unix :as unix]
            [jolt.exec.client :as ec])
  (:import [java.io File]))

(defn default-daemon-binary
  "Where a compiled exec daemon is looked up when opts do not name one:
  $JOLT_EXEC_DAEMON, else ~/.cache/jolt-microvm/exec-daemon. Build it with
  `jolt build -m jolt.exec.daemon -o exec-daemon`."
  []
  (or (System/getenv "JOLT_EXEC_DAEMON")
      (str (System/getProperty "user.home") "/.cache/jolt-microvm/exec-daemon")))

(defn- tcp-connect!
  "Open a TCP streaming session to the guest daemon at ip:port, retrying until
  timeout-ms — the daemon binds its ServerSocket a beat after the guest
  process is alive. (A recursive fn, not loop/recur: recur is not in tail
  position inside a catch.)"
  [ip port & {:keys [timeout-ms] :or {timeout-ms 30000}}]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    ((fn retry []
       (try (ec/open-session ip port)
            (catch Exception e
              (if (< (System/currentTimeMillis) deadline)
                (do (Thread/sleep 250) (retry))
                (throw e))))))))

(defn- vsock-path-from-vm
  "The host unix path of the VM's :listen? vsock tunnel at `port` — the VM
  record carries the boot opts — or nil when no such tunnel was booted."
  [vm port]
  (when-let [ports (get-in vm [:opts :vsock :unix-ports])]
    (some (fn [u]
            (let [[p th listen?] (cond
                                   (map? u) [(:port u) (:path u) (get u :listen? true)]
                                   (and (sequential? u) (= 2 (count u))) [(nth u 0) (nth u 1) true]
                                   :else [nil nil nil])]
              (when (and (= p port) (not= false listen?)) th)))
          ports)))

(defn- deliver-daemon
  "Deliver the exec daemon into a warm VM unless it is already a daemon-mode
  VM (which carries :daemon-port). Answers the stop! handle or nil."
  [vm daemon-binary daemon-port remote-dir]
  (when-not (some? (:daemon-port vm))
    (guest/start-guest-daemon!
     vm
     :daemon-binary (or daemon-binary (default-daemon-binary))
     :port daemon-port
     :remote-dir remote-dir)))

(defn- open-vsock
  "Path (b): start the guest vsock<->tcp bridge, locate the host unix tunnel,
  and connect a session through it. Answers [bridge session]."
  [vm opts vsock-port vsock-path daemon-port connect-timeout-ms]
  (let [vp (or vsock-port
               (throw (ex-info ":vsock transport needs :vsock-port" opts)))
        bridge (guest/start-guest-bridge! vm :vsock-port vp :daemon-port daemon-port)
        p (or vsock-path (vsock-path-from-vm vm vp))]
    (when-not (and p (.exists (File. p)))
      (throw (ex-info "no :listen? vsock tunnel path at :vsock-port"
                      (merge opts {:vsock-port vp :derived-path p}))))
    [bridge (unix/unix-session! p :timeout-ms connect-timeout-ms)]))

(defn session!
  "Open a multiplexed streaming session into a running VM's guest daemon.

  opts:
    :vm               required — a running VM record (jolt.microvm/start!) or
                      a daemon-mode VM (jolt.microvm.daemon/start-daemon!);
                      a daemon-mode VM already runs the daemon, a warm VM gets
                      it delivered here (glibc libs staged; see stream.guest)
    :transport        :tcp (default) or :vsock
    :daemon-binary    compiled exec daemon (default: default-daemon-binary)
    :daemon-port      guest TCP port for the daemon (default 8080)
    :vsock-port       guest AF_VSOCK port of the tunnel — REQUIRED for :vsock
    :vsock-path       host unix tunnel path — derived from the VM's boot opts
                      when absent
    :connect-timeout-ms session connect retry budget (default 30000)
    :remote-dir       guest staging dir for the daemon (default /tmp/jolt-exec)

  Returns a session map:

    {:session       the jolt.exec.client session handle (open-stream/run pass
                    through it; :session is also there for direct use)
     :transport     :tcp | :vsock
     :vm :daemon :bridge   the VM and whatever this call delivered
     :daemon-port   the guest daemon's TCP port
     :close!        tear down: close the session (wakes blocked readers,
                    kills guest streams), stop the bridge, stop the daemon.
                    Bounded; never stops the VM.}

  Throws when the VM has no :ip, :vsock lacks :vsock-port or a tunnel path,
  the daemon fails to start in the guest, or the bridge never reports
  LISTENING."
  [{:keys [vm transport daemon-binary daemon-port vsock-port vsock-path
           connect-timeout-ms remote-dir]
    :or {transport :tcp daemon-port 8080 connect-timeout-ms 30000}
    :as opts}]
  (when-not vm
    (throw (ex-info "session! needs :vm" opts)))
  (when-not (:ip vm)
    (throw (ex-info "VM has no :ip — is it started?" {:vm vm})))
  (let [dp (or (:daemon-port vm) daemon-port)
        daemon (deliver-daemon vm daemon-binary dp (or remote-dir "/tmp/jolt-exec"))
        [bridge sess] (case transport
                        :tcp [nil (tcp-connect! (:ip vm) dp :timeout-ms connect-timeout-ms)]
                        :vsock (open-vsock vm opts vsock-port vsock-path dp connect-timeout-ms)
                        (throw (ex-info "unknown :transport (want :tcp or :vsock)"
                                        {:transport transport})))]
    {:session sess
     :transport transport
     :vm vm
     :daemon daemon
     :bridge bridge
     :daemon-port dp
     :vsock-port vsock-port
     :close! (fn []
               (try (ec/close-session! sess) (catch Exception _ nil))
               (when bridge (try ((:stop! bridge)) (catch Exception _ nil)))
               (when daemon (try ((:stop! daemon)) (catch Exception _ nil)))
               :closed)}))

(defn open-stream
  "Start one streaming process on the session (see jolt.exec.client/open-stream
  for the handle). cmd is a vector of argv strings; optional :cwd and the
  :on-stdout/:on-stderr/:on-exit callbacks."
  [s cmd & opts]
  (apply ec/open-stream (:session s) cmd opts))

(defn run
  "Run cmd on the session to completion; answers {:stdout :stderr :exit}."
  [s cmd & {:keys [cwd]}]
  (ec/stream! (:session s) cmd :cwd cwd))

(defn close!
  "Tear the session down (and whatever it delivered: bridge, daemon). The VM
  keeps running — stop! it when you are done with it."
  [s]
  ((:close! s)))

(defmacro with-stream
  "Open a session from opts, bind it to sym, run body, close! in a finally."
  [[sym opts] & body]
  `(let [~sym (session! ~opts)]
     (try
       ~@body
       (finally (close! ~sym)))))
