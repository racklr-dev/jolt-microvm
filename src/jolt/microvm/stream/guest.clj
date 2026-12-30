;; SPDX-License-Identifier: MPL-2.0
;; Copyright (c) 2025-2026 James A. Munsch and jolt-microvm contributors
;;
;; Guest side of jolt-microvm streaming sessions: deliver the jolt-exec daemon
;; into a running (ssh-capable) VM and put a python3 AF_VSOCK<->TCP bridge in
;; front of it for the vsock path.
;;
;; The daemon binary is a jolt-build product: a glibc-linked ELF whose boot
;; payload it locates by reading its OWN executable (/proc/self/exe). That has
;; two consequences for delivery into a musl (alpine) guest:
;;
;;   * it must not be run through an external loader invocation
;;     (`ld-linux binary`) — /proc/self/exe would be the loader, not the binary,
;;     and the payload search fails. Instead the staged glibc loader is installed
;;     at the binary's PT_INTERP path (/lib64/ld-linux-x86-64.so.2) and the
;;     binary is exec'd directly, so the kernel loads the staged loader and
;;     /proc/self/exe stays the binary.
;;   * the loader and every glibc library must come from ONE coherent glibc set
;;     (the nix store path ldd resolved), or the mix segfaults. Non-glibc libs
;;     (libuuid) come from their ldd-resolved paths.
;;
;; The bridge is a pure byte pipe: the stream_id multiplexing lives in the
;; jolt-exec protocol, so one vsock tunnel carries every stream and libkrun
;; needs no per-stream awareness.
(ns jolt.microvm.stream.guest
  (:require [jolt.microvm.ssh :as ssh]
            [clojure.string :as str])
  (:import [java.io File]
           [java.nio.file Files Paths]
           [java.nio.file.attribute PosixFilePermissions]
           [java.util.concurrent TimeUnit]))

;;; ---------- guest file transfer ----------

(defn scp-upload!
  "Copy a local path into the guest over scp (the same host-key pinning and
  auth as ssh/ssh-exec). Answers {:stdout :stderr :exit}; throws on a nonzero
  exit or a 60s timeout. opts: :user (default sandbox), :recursive?."
  [vm local-path remote-path & {:keys [user recursive?] :or {user "sandbox"}}]
  (let [known (ssh/known-hosts-path! (:ip vm) (:host-public-key vm))]
    (try
      (let [argv (into-array String
                      (concat ["scp" "-i" (:private-key-path vm)
                               "-o" "StrictHostKeyChecking=yes"
                               "-o" (str "UserKnownHostsFile=" known)
                               "-o" "BatchMode=yes"
                               "-o" "ConnectTimeout=10"
                               "-o" "LogLevel=ERROR"]
                              (when recursive? ["-r"])
                              [local-path (str user "@" (:ip vm) ":" remote-path)]))
            proc (.start (ProcessBuilder. argv))
            out (ssh/drain-reader! (.getInputStream proc))
            err (ssh/drain-reader! (.getErrorStream proc))]
        (when-not (.waitFor proc 60000 TimeUnit/MILLISECONDS)
          (.destroyForcibly proc)
          (throw (ex-info "scp upload timed out" {:local local-path :remote remote-path})))
        (let [r {:stdout @out :stderr @err :exit (.exitValue proc)}]
          (when-not (zero? (:exit r))
            (throw (ex-info "scp upload failed" (assoc r :local local-path :remote remote-path))))
          r))
      (finally (.delete (java.io.File. known))))))

(defn guest-exec!
  "Run a command in the guest over the ssh exec (no nix env — the daemon and
  bridge need none). opts: :timeout-ms (default 15000). Throws on nonzero exit."
  [vm command & {:keys [timeout-ms] :or {timeout-ms 15000}}]
  (let [r (ssh/ssh-exec (:ip vm) (:private-key-path vm) (:host-public-key vm)
                        command :timeout-ms timeout-ms)
        _ (when-not (zero? (or (:exit r) 1))
            (throw (ex-info (str "guest command failed (" (:exit r) "): " command) r)))]
    r))

(defn- guest-exec-raw
  "Like guest-exec! but never throws — answers {:stdout :stderr :exit} even on
  a nonzero exit, for liveness probes and log tails."
  [vm command & {:keys [timeout-ms] :or {timeout-ms 15000}}]
  (ssh/ssh-exec (:ip vm) (:private-key-path vm) (:host-public-key vm)
                command :timeout-ms timeout-ms))

(defn- kill-guest-pid!
  "Kill the guest process recorded in pid-file (bounded; a dead guest or a
  missing pid file is not an error — teardown must never hang or throw)."
  [vm pid-file]
  (try
    (ssh/ssh-exec (:ip vm) (:private-key-path vm) (:host-public-key vm)
                  (str "kill $(cat " pid-file ") 2>/dev/null; rm -f " pid-file)
                  :timeout-ms 10000)
    (catch Exception _ nil)))

;;; ---------- coherent glibc staging ----------

(defn- glibc-lib-name?
  "True for the glibc-set libraries that must come from ONE coherent set with
  the loader (mixing a nix loader with another distro's libc segfaults)."
  [name]
  (or (str/starts-with? name "libc.")
      (str/starts-with? name "libm.")
      (str/starts-with? name "libpthread.")
      (str/starts-with? name "libdl.")
      (str/starts-with? name "librt.")
      (str/starts-with? name "libresolv.")
      (str/starts-with? name "libnsl.")
      (str/starts-with? name "libutil.")
      (str/starts-with? name "ld-linux")))

(defn- ldd-resolved-libs
  "The absolute paths ldd resolves for a binary (the '=>' column: glibc, the
  jolt runtime libs, and the dynamic loader; vdso lines carry no '=>')."
  [binary]
  (let [proc (.start (ProcessBuilder. (into-array String ["ldd" binary])))
        out (ssh/drain! (.getInputStream proc))]
    (.waitFor proc 10 TimeUnit/SECONDS)
    (keep (fn [line] (second (re-find #"=>\s+(\S+)" line)))
          (str/split-lines out))))

(defn- loader-lib-dir
  "The lib directory a glibc loader keeps its companions in: the loader lives
  in <store>/lib64, the libraries in <store>/lib (nix glibc layout)."
  [loader-path]
  (let [lib64 (.getParentFile (File. loader-path))
        store (.getParentFile lib64)]
    (when store (.getAbsolutePath (File. store "lib")))))

(defn- coherent-source
  "Where to source `ldd-path` from so the whole glibc set is coherent: glibc
  libraries come from the loader's sibling lib dir; anything else (libuuid, the
  jolt runtime libs) keeps its ldd-resolved path."
  [ldd-path loader-path name]
  (if (glibc-lib-name? name)
    (or (let [dir (loader-lib-dir loader-path)]
          (when dir
            (let [f (File. dir name)]
              (when (.exists f) (.getAbsolutePath f)))))
        ldd-path)                    ; no sibling set: fall back (may segfault)
    ldd-path))

(defn stage-daemon!
  "Stage the daemon binary and every library it resolves into a local dir,
  ready to scp into a guest. Answers {:dir D :loader L :interp I}: inside the
  guest the loader L is installed at the binary's PT_INTERP path I (default
  /lib64/ld-linux-x86-64.so.2) and the daemon runs directly as
  LD_LIBRARY_PATH=D D/exec-daemon PORT. The glibc set is taken coherently from
  the loader's own store path. L nil when the binary is static — then run
  D/exec-daemon directly with no staging."
  [daemon-binary stage-dir]
  (when-not (.exists (File. daemon-binary))
    (throw (ex-info "daemon-binary not found — build it: jolt build -m jolt.exec.daemon -o exec-daemon"
                    {:daemon-binary daemon-binary})))
  (.mkdirs (File. stage-dir))
  (let [bin (str stage-dir "/exec-daemon")]
    (Files/copy (Paths/get daemon-binary (make-array String 0))
                (Paths/get bin (make-array String 0))
                (into-array java.nio.file.CopyOption
                            [java.nio.file.StandardCopyOption/REPLACE_EXISTING]))
    (Files/setPosixFilePermissions (Paths/get bin (make-array String 0))
                                   (PosixFilePermissions/fromString "rwxr-xr-x"))
    (let [libs (ldd-resolved-libs daemon-binary)
          loader (some (fn [p] (when (str/starts-with? (.getName (File. p)) "ld-") p)) libs)]
      (doseq [lib libs]
        (let [name (.getName (File. lib))
              src (coherent-source lib loader name)
              dst (str stage-dir "/" name)]
          (Files/copy (Paths/get src (make-array String 0))
                      (Paths/get dst (make-array String 0))
                      (into-array java.nio.file.CopyOption
                                  [java.nio.file.StandardCopyOption/REPLACE_EXISTING]))))
    {:dir stage-dir
     :loader (when loader (.getName (File. loader)))
     :interp "/lib64/ld-linux-x86-64.so.2"
     :libs (map #(File. %) libs)})))

(defn start-guest-daemon!
  "Deliver the jolt-exec daemon into a running VM and start it listening on
  `port` (guest-side, default 8080). The daemon is the guest side of BOTH
  streaming paths: path (a) reaches it over the tap network at ip:port; path
  (b) reaches it through the vsock bridge (start-guest-bridge!). Answers
  {:port :pid-file :stop!}; stop! kills it over ssh (bounded, never throws).

  opts: :daemon-binary (required — a `jolt build -m jolt.exec.daemon -o`
  output), :port, :remote-dir (default /tmp/jolt-exec), :start-timeout-ms
  (liveness wait, default 20000)."
  [vm & {:keys [daemon-binary port remote-dir start-timeout-ms]
         :or {port 8080 remote-dir "/tmp/jolt-exec" start-timeout-ms 20000}}]
  (let [stage-dir (str (System/getProperty "java.io.tmpdir") "/jolt-stream-stage-"
                       (java.util.UUID/randomUUID))
        {:keys [loader interp]} (stage-daemon! daemon-binary stage-dir)
        pid-file "/tmp/jolt-exec-daemon.pid"
        log "/tmp/jolt-exec-daemon.log"
        ;; Install the staged loader at the binary's PT_INTERP path and exec the
        ;; binary directly (NOT through the loader — /proc/self/exe must stay the
        ;; binary so its boot-payload trailer is found). LD_LIBRARY_PATH points
        ;; the staged loader at the coherent glibc set beside the binary.
        run (if loader
              (str "mkdir -p " (.getParent (File. interp)) " && cp " remote-dir "/" loader
                   " " interp " && LD_LIBRARY_PATH=" remote-dir " " remote-dir "/exec-daemon")
              (str remote-dir "/exec-daemon"))]
    (try
      (guest-exec! vm (str "rm -rf " remote-dir))
      (scp-upload! vm stage-dir remote-dir :recursive? true)
      (guest-exec! vm (str "rm -f " pid-file " " log "; nohup " run " " port
                           " >" log " 2>&1 & echo $! > " pid-file))
      ;; liveness: the daemon process must be alive within the timeout
      (let [deadline (+ (System/currentTimeMillis) start-timeout-ms)
            alive? (loop []
                     (let [r (guest-exec-raw vm (str "kill -0 $(cat " pid-file ") 2>/dev/null && echo ALIVE"))]
                       (cond
                         (str/includes? (:stdout r) "ALIVE") true
                         (> (System/currentTimeMillis) deadline) false
                         :else (do (Thread/sleep 500) (recur)))))]
        (when-not alive?
          (let [log-content (:stdout (guest-exec-raw vm (str "cat " log " 2>/dev/null")))]
            (kill-guest-pid! vm pid-file)
            (throw (ex-info "guest exec daemon died on start" {:log log-content}))))
        {:port port
         :pid-file pid-file
         :log log
         :stop! (fn [] (kill-guest-pid! vm pid-file))})
      (finally
        (try (Files/deleteDirectory? (Paths/get stage-dir (make-array String 0))) nil
             (catch Exception _ nil))))))

;;; ---------- vsock bridge ----------

(def bridge-script
  "The guest side of path (b): an AF_VSOCK listener piping each tunneled host
  connection to the guest-local daemon's TCP port. A byte pipe in both
  directions — the stream_id multiplexing lives in the jolt-exec protocol, so
  one tunnel carries every concurrent stream. It rides out the two races the
  tunnel has: libkrun drops a host connection made before the guest listens
  (the retry loop below simply never accepts until then), and the daemon may
  still be starting (each accept dials the TCP port with a bounded retry).
  Writes LISTENING to its ready file once bound."
  (str "import socket, sys, threading, time\n"
       "vport, tport = int(sys.argv[1]), int(sys.argv[2])\n"
       "out = open('/tmp/jolt-stream-bridge.out', 'w')\n"
       "def pipe(a, b):\n"
       "    try:\n"
       "        while True:\n"
       "            d = a.recv(65536)\n"
       "            if not d:\n"
       "                break\n"
       "            b.sendall(d)\n"
       "    except OSError:\n"
       "        pass\n"
       "    finally:\n"
       "        try:\n"
       "            b.shutdown(socket.SHUT_WR)\n"
       "        except OSError:\n"
       "            pass\n"
       "def dial():\n"
       "    for _ in range(120):\n"
       "        try:\n"
       "            u = socket.create_connection(('127.0.0.1', tport), 2)\n"
       "            u.settimeout(None)  # the connect timeout persists; idle >2s kills the return pipe\n"
       "            return u\n"
       "        except OSError:\n"
       "            time.sleep(0.5)\n"
       "    return None\n"
       "s = socket.socket(socket.AF_VSOCK, socket.SOCK_STREAM)\n"
       "s.bind((socket.VMADDR_CID_ANY, vport))\n"
       "s.listen(16)\n"
       "out.write('LISTENING\\n')\n"
       "out.flush()\n"
       "while True:\n"
       "    c, _ = s.accept()\n"
       "    u = dial()\n"
       "    if u is None:\n"
       "        c.close()\n"
       "        continue\n"
       "    threading.Thread(target=pipe, args=(c, u), daemon=True).start()\n"
       "    threading.Thread(target=pipe, args=(u, c), daemon=True).start()\n"))

(defn start-guest-bridge!
  "Deliver the vsock<->tcp bridge into a running VM and start it: AF_VSOCK
  port `vsock-port` (the port the VM was booted with in its :listen? unix
  tunnel) piping to the guest-local daemon's TCP `daemon-port`. Waits (bounded
  by :timeout-ms, default 90000) until the bridge reports LISTENING — the
  host must not connect before that (libkrun drops early connections).
  Answers {:vsock-port :daemon-port :ready-file :stop!}."
  [vm & {:keys [vsock-port daemon-port timeout-ms]
         :or {daemon-port 8080 timeout-ms 90000}}]
  (when-not (and (integer? vsock-port) (pos? vsock-port))
    (throw (ex-info "start-guest-bridge! needs a :vsock-port" {:vsock-port vsock-port})))
  (let [script (str (System/getProperty "java.io.tmpdir") "/jolt-stream-bridge-"
                    (java.util.UUID/randomUUID) ".py")
        ready-file "/tmp/jolt-stream-bridge.out"
        pid-file "/tmp/jolt-stream-bridge.pid"]
    (spit script bridge-script)
    (try
      (guest-exec! vm (str "rm -f " ready-file " " pid-file))
      (scp-upload! vm script "/tmp/jolt-stream-bridge.py")
      (guest-exec! vm (str "rm -f /tmp/jolt-stream-bridge.log; nohup python3 "
                           "/tmp/jolt-stream-bridge.py " vsock-port " " daemon-port
                           " >/tmp/jolt-stream-bridge.log 2>&1 & echo $! > " pid-file))
      (let [deadline (+ (System/currentTimeMillis) timeout-ms)
            ready? (loop []
                     (let [r (try (guest-exec-raw vm (str "cat " ready-file " 2>/dev/null"))
                                  (catch Exception _ {:stdout ""}))]
                       (cond
                         (str/includes? (:stdout r) "LISTENING") true
                         (> (System/currentTimeMillis) deadline) false
                         :else (do (Thread/sleep 500) (recur)))))]
        (when-not ready?
          (let [log-content (:stdout (try (guest-exec-raw vm "cat /tmp/jolt-stream-bridge.log 2>/dev/null")
                                          (catch Exception _ {:stdout ""})))]
            (kill-guest-pid! vm pid-file)
            (throw (ex-info "guest vsock bridge never reported LISTENING" {:log log-content}))))
        {:vsock-port vsock-port
         :daemon-port daemon-port
         :ready-file ready-file
         :stop! (fn [] (kill-guest-pid! vm pid-file))})
      (finally (try (.delete (File. script)) (catch Exception _ nil))))))
