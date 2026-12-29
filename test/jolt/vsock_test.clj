;; SPDX-License-Identifier: MPL-2.0
;; Copyright (c) 2025-2026 James A. Munsch and jolt-microvm contributors

;; vsock feature tests.
;;
;; Pure: jolt.microvm.vsock's normalization — :vsock option shapes, the CLI's
;; --vsock HOST_PATH:PORT parsing, and the cfg round-trip the runner uses.
;;
;; E2E (JOLT_MICROVM_SMOKE=1, needs /dev/kvm): BOTH directions of a unix socket
;; crossing a real guest over virtio-vsock —
;;   host->guest: the guest python3 (seeded via apk) connects to
;;     (VMADDR_CID_HOST=2, port) and the host's unix socket answers;
;;   guest->host: libkrun binds a host unix path (:listen? true) and tunnels the
;;     host's connection to the guest's AF_VSOCK listener;
;;   warm session: start! carries :vsock through the runner, then an ssh exec
;;     in the running VM reaches the host socket.
;; The host side of every tunnel is a pure-jolt unix socket server/client built
;; on libc syscalls via jolt.ffi (the pattern jolt.libkrun.input uses); the
;; guest side is python3's AF_VSOCK, which alpine's python supports.
;; Run: JOLT_MICROVM_SMOKE=1 jolt run test/jolt/vsock_test.clj
(ns jolt.microvm.vsock-test
  (:require [jolt.microvm.vsock :as vs]
            [jolt.microvm :as vm]
            [jolt.ffi :as ffi]
            [clojure.test :as t]
            [clojure.string :as str]))

;; -- pure: option normalization ----------------------------------------------

(defn normalize-unix-port-shapes []
  (t/is (= {"port" 100 "path" "/tmp/a.sock" "listen" false}
           (vs/normalize-unix-port {:port 100 :path "/tmp/a.sock"})))
  (t/is (= {"port" 100 "path" "/tmp/a.sock" "listen" true}
           (vs/normalize-unix-port {:port 100 :path "/tmp/a.sock" :listen? true})))
  (t/is (= {"port" 7 "path" "/tmp/b.sock" "listen" false}
           (vs/normalize-unix-port [7 "/tmp/b.sock"])))
  (t/is (= {"port" 7 "path" "/tmp/b.sock" "listen" false}
           (vs/normalize-unix-port {7 "/tmp/b.sock"})))
  (t/is (thrown? Exception (vs/normalize-unix-port {:port 0 :path "/tmp/a.sock"})))
  (t/is (thrown? Exception (vs/normalize-unix-port {:port 5 :path ""})))
  (t/is (thrown? Exception (vs/normalize-unix-port "nope"))))

(defn parse-vsock-arg-shapes []
  (t/is (= {:port 100 :path "/run/agent.sock" :listen? false}
           (vs/parse-vsock-arg "/run/agent.sock:100")))
  (t/is (= {:port 100 :path "/run/agent.sock" :listen? true}
           (vs/parse-vsock-arg "/run/agent.sock:100:listen")))
  (t/is (= {:port 100 :path "/tmp/x.sock" :listen? true}
           (vs/parse-vsock-arg "/tmp/x.sock:100:tunnel")))
  ;; a path may contain colons: everything before the port token is the path
  (t/is (= {:port 5 :path "/tmp/a:b.sock" :listen? false}
           (vs/parse-vsock-arg "/tmp/a:b.sock:5")))
  (t/is (thrown? Exception (vs/parse-vsock-arg "/tmp/only")))
  (t/is (thrown? Exception (vs/parse-vsock-arg "/tmp/x:notaport"))))

(defn normalize-shapes []
  (t/is (nil? (vs/normalize nil)))
  (t/is (nil? (vs/normalize false)))
  (let [m (vs/normalize {:unix-ports [{:port 1 :path "/tmp/a.sock"}]})]
    (t/is (= 3 (get m "cid")))
    (t/is (= 0 (get m "tsi_features")))
    (t/is (= [{"port" 1 "path" "/tmp/a.sock" "listen" false}] (get m "unix_ports")))
    (t/is (= [] (get m "port_forwards")))
    (t/is (nil? (get m "proxy_limit"))))
  (let [m (vs/normalize {:cid 9 :tsi-features 3
                         :unix-ports [[10 "/tmp/a.sock"] {20 "/tmp/b.sock"}]
                         :port-forwards ["300:400"]
                         :proxy-limit 16})]
    (t/is (= 9 (get m "cid")))
    (t/is (= 3 (get m "tsi_features")))
    (t/is (= 2 (count (get m "unix_ports"))))
    (t/is (= ["300:400"] (get m "port_forwards")))
    (t/is (= 16 (get m "proxy_limit"))))
  (t/is (thrown? Exception (vs/normalize {:port-forwards ["nonsense"]})))
  (t/is (thrown? Exception (vs/normalize 42))))

(defn from-cfg-roundtrip []
  (let [opts {:cid 4 :tsi-features 2
              :unix-ports [{:port 100 :path "/tmp/a.sock" :listen? true}]
              :port-forwards ["300:400"] :proxy-limit 8}
        m (vs/normalize opts)]
    (t/is (= opts (vs/from-cfg m))))
  (t/is (nil? (vs/from-cfg nil))))

(defn pure-tests []
  (t/reset-report!)
  (normalize-unix-port-shapes)
  (parse-vsock-arg-shapes)
  (normalize-shapes)
  (from-cfg-roundtrip)
  (let [f (t/n-fail)]
    (println "vsock pure tests:" (if (zero? f) "all PASS" (str f " FAILURES")))
    (when (pos? f) (System/exit 1))))

;; -- host-side unix socket fixtures (libc via jolt.ffi) ------------------------

(ffi/defcfn c-socket     "socket"     [:int :int :int] :int)
(ffi/defcfn c-bind       "bind"       [:int :pointer :int] :int)
(ffi/defcfn c-listen     "listen"     [:int :int] :int)
(ffi/defcfn c-connect    "connect"    [:int :pointer :int] :int)
(ffi/defcfn c-accept     "accept"     [:int :pointer] :int)
(ffi/defcfn c-read       "read"       [:int :pointer :size_t] :ssize_t)
(ffi/defcfn c-write      "write"      [:int :pointer :size_t] :ssize_t)
(ffi/defcfn c-close      "close"      [:int] :int)
(ffi/defcfn c-unlink     "unlink"     [:string] :int)
(ffi/defcfn c-fcntl      "fcntl"      [:int :int :int] :int)
(ffi/defcfn c-setsockopt "setsockopt" [:int :int :int :pointer :int] :int)

(def ^:private af-unix 1)
(def ^:private sock-stream 1)
(def ^:private sockaddr-un-len 110)
(def ^:private f-setfl 4)
(def ^:private o-nonblock 2048)   ; Linux x86_64 O_NONBLOCK
(def ^:private so-rcvtimeo 20)

(defn- sockaddr-un!
  "A sockaddr_un for path: sun_family AF_UNIX + the NUL-free path bytes."
  [path]
  (let [b (.getBytes path "UTF-8")
        p (ffi/alloc sockaddr-un-len)]
    (ffi/write p :uint16 af-unix 0)
    (dotimes [i (alength b)] (ffi/write p :uint8 (aget b i) (+ 2 i)))
    p))

(defn- rcvtimeo!
  "Bound a socket's recv() to `secs` seconds (SO_RCVTIMEO is a struct timeval),
  so a tunnel that never answers returns -1 instead of blocking forever."
  [fd secs]
  (let [tv (ffi/alloc 16)]
    (ffi/write tv :int64 secs 0)
    (ffi/write tv :int64 0 8)
    (c-setsockopt fd 1 so-rcvtimeo tv 16)))

(defn unix-echo-server!
  "Listen on the unix path; each accepted connection reads one message and
  answers 'echo:'+msg. The listen socket is O_NONBLOCK so the accept loop polls
  (Thread/sleep) instead of blocking in a foreign call — a blocked c-accept
  cannot be woken by close(), so a polling loop is what lets :stop! actually
  retire the thread. :stop! sets the flag, then unlinks + closes."
  [path]
  (let [fd (c-socket af-unix sock-stream 0)]
    (when (neg? fd) (throw (ex-info "socket() failed" {})))
    (let [addr (sockaddr-un! path)]
      (when (neg? (c-bind fd addr sockaddr-un-len))
        (throw (ex-info "bind() failed" {:path path})))
      (when (neg? (c-listen fd 4))
        (throw (ex-info "listen() failed" {:path path})))
      (c-fcntl fd f-setfl o-nonblock)
      (let [stop? (atom false)]
        (future
          (try
            (loop []
              (when-not @stop?
                (let [c (c-accept fd ffi/null)]
                  (if (pos? c)
                    (do
                      ;; the accepted fd inherits O_NONBLOCK; make it blocking
                      ;; (bounded by SO_RCVTIMEO) so the read waits for the peer
                      (c-fcntl c f-setfl 0)
                      (rcvtimeo! c 15)
                      (let [buf (ffi/alloc 4096)
                            n (c-read c buf 4096)]
                        (when (pos? n)
                          (let [reply (str "echo:" (ffi/read-bytes buf n))
                                rp (ffi/alloc 4096)
                                rn (ffi/write-bytes rp reply)]
                            (c-write c rp rn)))
                        (c-close c))
                      (recur))
                    (do (Thread/sleep 50) (recur))))))
            (catch Exception _ nil)))
        {:path path
         :stop! (fn [] (reset! stop? true) (Thread/sleep 120)
                  (c-unlink path) (c-close fd))}))))

(defn unix-connect!
  "Connect to the unix path, send msg, read the reply, close. libkrun binds a
  :listen? tunnel path only once the VM realizes the device, and a tunnel drops
  the connection if the guest is not listening yet, so the WHOLE attempt (not
  just the connect) retries until a reply arrives or timeout-ms passes. The
  per-try recv is bounded by SO_RCVTIMEO. Answers the reply string, or nil."
  [path msg & {:keys [timeout-ms] :or {timeout-ms 120000}}]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [fd (c-socket af-unix sock-stream 0)
            addr (sockaddr-un! path)
            ;; connect() returns 0 ON SUCCESS and a negative errno on failure,
            ;; so success is (not (neg? ...)) -- a (pos? ...) check misreads
            ;; success as failure and leaves the tunnel to drop the connection.
            ok (and (pos? fd) (not (neg? (c-connect fd addr sockaddr-un-len))))]
        (if (not ok)
          (do (when (pos? fd) (c-close fd))
              (if (< (System/currentTimeMillis) deadline)
                (do (Thread/sleep 250) (recur))
                nil))
          (do (rcvtimeo! fd 10)
              (let [buf (ffi/alloc 4096)
                    mb (ffi/alloc 4096)
                    mn (ffi/write-bytes mb msg)
                    _ (c-write fd mb mn)
                    n (c-read fd buf 4096)]
                (c-close fd)
                (if (pos? n)
                  (ffi/read-bytes buf n)
                  (if (< (System/currentTimeMillis) deadline)
                    (do (Thread/sleep 250) (recur))
                    nil)))))))))

;; -- e2e: real guests over virtio-vsock ----------------------------------------

(def ^:private e2e-image "alpine:latest")

(def guest-connect-script
  "Guest side of HOST->GUEST: connect to (VMADDR_CID_HOST=2, port), send a
  message, print the reply the host's unix socket echoes back."
  (str "import socket,sys\n"
       "s=socket.socket(socket.AF_VSOCK,socket.SOCK_STREAM)\n"
       "s.connect((2,int(sys.argv[1])))\n"
       "s.sendall(b\"ping-from-guest\")\n"
       "print(\"reply:\"+s.recv(4096).decode(),end=\"\")\n"
       "s.close()\n"))

(def guest-listen-script
  "Guest side of GUEST->HOST: bind VMADDR_CID_ANY on the port, accept
  connections until one delivers data, echo it back, print what it saw. The
  loop rides out libkrun dropping host connections made before the guest is
  listening on vsock."
  (str "import socket,sys\n"
       "s=socket.socket(socket.AF_VSOCK,socket.SOCK_STREAM)\n"
       "s.bind((socket.VMADDR_CID_ANY,int(sys.argv[1])))\n"
       "s.listen(5)\n"
       "while True:\n"
       "    c,_=s.accept()\n"
       "    d=c.recv(4096)\n"
       "    if d:\n"
       "        c.sendall(b'echo:'+d)\n"
       "        print('guest-saw:'+d.decode(),end='')\n"
       "        c.close()\n"
       "        break\n"
       "    c.close()\n"))

(defn- tmp-sock [name]
  (str (System/getProperty "java.io.tmpdir") "/jolt-vsock-" name "-"
       (java.util.UUID/randomUUID) ".sock"))

(defn- shq [s]
  (str "'" (str/replace s "'" "'\\''") "'"))

(defn e2e-host-to-guest []
  (let [path (tmp-sock "h2g")
        server (unix-echo-server! path)]
    (try
      (let [r (vm/run-image! {:image e2e-image
                              :packages ["python3"]
                              :cmd ["python3" "-c" guest-connect-script "5001"]
                              :vsock {:unix-ports [{:port 5001 :path path}]}
                              :project-dir (System/getProperty "user.dir")
                              :timeout-ms 300000})]
        (t/is (zero? (or (:exit r) 1)) (str "run-image! failed: " r))
        (t/is (str/includes? (:stdout r) "reply:echo:ping-from-guest")
              (str "guest did not get the host's echo: " r)))
      (finally (:stop! server)))))

(def guest-listen-bg-script
  "Guest background listener for the warm-session guest->host test: bind
  VMADDR_CID_ANY on the port, accept connections until one delivers data,
  echo it, and write what it saw to /tmp/jolt-vsock-g2h.out. Run with nohup
  so it outlives the ssh exec that started it."
  (str "import socket,sys\n"
       "out=open('/tmp/jolt-vsock-g2h.out','w')\n"
       "s=socket.socket(socket.AF_VSOCK,socket.SOCK_STREAM)\n"
       "s.bind((socket.VMADDR_CID_ANY,int(sys.argv[1])))\n"
       "s.listen(5)\n"
       "out.write('LISTENING\\n'); out.flush()\n"
       "while True:\n"
       "    c,_=s.accept()\n"
       "    c.settimeout(30)\n"
       "    try:\n"
       "        d=c.recv(4096)\n"
       "    except socket.timeout:\n"
       "        d=b''\n"
       "    if d:\n"
       "        c.sendall(b'echo:'+d)\n"
       "        out.write('guest-saw:'+d.decode()+'\\n'); out.flush()\n"
       "        c.close()\n"
       "        break\n"
       "    c.close()\n"))

(defn e2e-guest-to-host []
  ;; Sequenced warm session (no race): boot with :vsock listen=true, start the
  ;; guest vsock listener in the background, WAIT until it reports LISTENING,
  ;; then connect from the host. For :listen? true libkrun binds `path` itself,
  ;; so the host side is the client (unix-connect!), not an echo server.
  (let [path (tmp-sock "g2h")
        v (vm/start! {:image e2e-image
                      :packages ["python3"]
                      :vsock {:unix-ports [{:port 5002 :path path :listen? true}]}
                      :project-dir (System/getProperty "user.dir")})]
    (try
      (vm/exec! v "rm -f /tmp/jolt-vsock-g2h.out")
      (vm/exec! v (str "nohup python3 -c " (shq guest-listen-bg-script) " 5002 >/dev/null 2>&1 &"))
      ;; wait for the guest listener to bind (up to 60s)
      (let [deadline (+ (System/currentTimeMillis) 60000)
            ready? (loop []
                     (let [r (vm/exec v "cat /tmp/jolt-vsock-g2h.out 2>/dev/null")]
                       (if (str/includes? (:stdout r) "LISTENING")
                         true
                         (if (< (System/currentTimeMillis) deadline)
                           (do (Thread/sleep 500) (recur))
                           false))))]
        (t/is ready? "guest vsock listener never reported LISTENING")
        (when ready?
          (let [reply (unix-connect! path "ping-from-host" :timeout-ms 30000)]
            (t/is (= "echo:ping-from-host" reply)
                  (str "host did not get the guest's echo: " reply))
            (let [r (vm/exec v "cat /tmp/jolt-vsock-g2h.out")]
              (t/is (str/includes? (:stdout r) "guest-saw:ping-from-host")
                    (str "guest did not see the host's message: " r))))))
      (finally
        (vm/stop! v)
        (when (.exists (java.io.File. path)) (c-unlink path))))))

(defn e2e-warm-session []
  (let [path (tmp-sock "warm")
        server (unix-echo-server! path)]
    (try
      (let [v (vm/start! {:image e2e-image
                          :packages ["python3"]
                          :vsock {:unix-ports [{:port 5003 :path path}]}
                          :project-dir (System/getProperty "user.dir")})]
        (try
          (t/is (some? (get-in v [:opts :vsock])) "VM record carries the vsock opts")
          (let [r (vm/exec v (str "python3 -c " (shq guest-connect-script) " 5003"))]
            (t/is (zero? (or (:exit r) 1)) (str "warm guest exec failed: " r))
            (t/is (str/includes? (:stdout r) "reply:echo:ping-from-guest")
                  (str "warm guest did not get the echo: " r)))
          (finally (vm/stop! v))))
      (finally (:stop! server)))))

(defn vsock-e2e []
  (t/reset-report!)
  (println "vsock e2e: host->guest (host unix socket exposed at a vsock port)")
  (e2e-host-to-guest)
  (println "vsock e2e: guest->host (guest vsock listener tunneled to a host unix path)")
  (e2e-guest-to-host)
  (println "vsock e2e: warm session (start! :vsock + ssh exec)")
  (e2e-warm-session)
  (let [f (t/n-fail)]
    (println "vsock e2e:" (if (zero? f) "all PASS" (str f " FAILURES")))
    (when (pos? f) (System/exit 1))))

(defn -main [& _]
  (pure-tests)
  (when (System/getenv "JOLT_MICROVM_SMOKE")
    (vsock-e2e)))

(pure-tests)
(when (System/getenv "JOLT_MICROVM_SMOKE")
  (vsock-e2e))
