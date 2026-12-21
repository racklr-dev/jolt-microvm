;; SSH transport into the guest: banner wait, one-off known_hosts pin, a
;; persistent ControlMaster exec, and the drain helper. x11-exec and attach!
;; reuse drain!/known-hosts-path!, so they live here, public.
(ns jolt.microvm.ssh
  (:require [clojure.string :as str]
            [jolt.microvm.platform :as platform])
  (:import [java.net Socket InetSocketAddress]
           [java.io ByteArrayOutputStream]))

(defn wait-for-ssh!
  "Connect and read the SSH banner to confirm sshd is serving.
  Returns :ok or throws after timeout-ms."
  [port timeout-ms]
  (let [start (System/currentTimeMillis)]
    (loop []
      (let [result (try
                     (let [s (Socket.)]
                       (try
                         (.connect s (InetSocketAddress. "127.0.0.1" port) 500)
                         (.setSoTimeout s 1000)
                         (let [buf (byte-array 64)
                               n (.read (.getInputStream s) buf)]
                           (.close s)
                           (if (and (pos? n)
                                    (str/starts-with? (String. buf 0 n) "SSH-"))
                             :banner
                             :no-banner))
                         (catch Exception _ (.close s) :fail)))
                     (catch Exception _ :fail))]
        (cond
          (= :banner result) :ok
          (> (- (System/currentTimeMillis) start) timeout-ms)
          (throw (ex-info "timed out waiting for SSH" {:port port}))
          :else (do (Thread/sleep 100) (recur)))))))

(defn drain!
  "Read an InputStream to EOF and return its bytes as a UTF-8 string."
  [in]
  (let [baos (ByteArrayOutputStream.)
        buf (byte-array 8192)]
    (loop []
      (let [n (.read in buf)]
        (when (pos? n)
          (.write baos buf 0 n)
          (recur))))
    (String. (.toByteArray baos) "UTF-8")))

(defn drain-reader!
  "drain! on a daemon Java thread, as a promise. `future` is deliberately
  avoided: jolt's future pool runs on fibers, and deref'ing one from an
  ensemble actor's fiber parks the fiber while its carrier holds a counted
  lock (\"a fiber cannot leave the CPU while its carrier holds a counted
  lock\") — a daemon thread + promise deref-with-timeout does not."
  [in]
  (let [p (promise)]
    (doto (Thread. (fn [] (try (deliver p (drain! in))
                               (catch Throwable _ (deliver p "")))))
      (.setDaemon true)
      (.start))
    p))

(defn known-hosts-path!
  "Write a one-off known_hosts pinning the guest host key to host:22."
  [host host-public-key]
  (let [known (platform/ssh-path (str (platform/temp-dir) "/jolt-known-" (java.util.UUID/randomUUID)))]
    (spit known (str host " " host-public-key "\n"))
    known))

(defn- ssh-control-path [user host]
  (str (System/getProperty "java.io.tmpdir") "/jolt-ssh-ctl-" user "-" host))

(defn- ssh-mux-args [user host]
  ;; Native Win32 OpenSSH has no AF_UNIX control sockets ("getsockname failed:
  ;; Not a socket"), so mux only on Unix-like hosts.
  (when-not (platform/windows?)
    ["-o" "ControlMaster=auto"
     "-o" (str "ControlPath=" (ssh-control-path user host))
     "-o" "ControlPersist=120"]))

(defn ssh-exec
  "Run command in the guest over SSH, verifying the injected host key. host is
  the guest's IP. Reuses a persistent SSH connection (ControlMaster) keyed by
  host. Returns {:stdout :stderr :exit}. opts: :timeout-ms (default 300000),
  :interrupt (an atom polled while the command runs; when truthy the ssh
  process is killed and the result carries :interrupted? true),
  :interrupt-poll-ms (default 50)."
  [host private-key-path host-public-key command & {:keys [timeout-ms interrupt interrupt-poll-ms user]
                                                    :or {timeout-ms 300000 interrupt-poll-ms 50 user "sandbox"}}]
  (let [known (known-hosts-path! host host-public-key)]
    (try
      (let [argv (into-array String (concat ["ssh" "-i" private-key-path
                                             "-o" "StrictHostKeyChecking=yes"
                                             "-o" (str "UserKnownHostsFile=" known)
                                             "-o" "BatchMode=yes"
                                             "-o" "ConnectTimeout=10"
                                             "-o" "LogLevel=ERROR"]
                                            (ssh-mux-args user host)
                                            [(str user "@" host) command]))
            proc (.start (ProcessBuilder. argv))
            out (drain-reader! (.getInputStream proc))
            err (drain-reader! (.getErrorStream proc))]
        (loop [deadline (+ (System/currentTimeMillis) timeout-ms)]
          (if (.waitFor proc interrupt-poll-ms java.util.concurrent.TimeUnit/MILLISECONDS)
            (let [r {:stdout @out :stderr @err :exit (.exitValue proc)}]
              ;; ssh exit 255 = connection failure. Drop the persistent
              ;; control socket so the next exec does not reuse a dead mux.
              (when (= 255 (:exit r))
                (.delete (java.io.File. (ssh-control-path user host))))
              r)
            (cond
              (and interrupt @interrupt)
              (do (.destroyForcibly proc)
                  {:stdout (deref out 1000 "") :stderr (deref err 1000 "")
                   :exit nil :interrupted? true})

              (> (System/currentTimeMillis) deadline)
              (do (.destroyForcibly proc)
                  (future-cancel out)
                  (future-cancel err)
                  (throw (ex-info "ssh command timed out" {:command command :timeout-ms timeout-ms})))

              :else (recur deadline)))))
      (finally (.delete (java.io.File. known))))))

;; -- runner ------------------------------------------------------------------
