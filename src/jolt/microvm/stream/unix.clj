;; SPDX-License-Identifier: MPL-2.0
;; Copyright (c) 2025-2026 James A. Munsch and jolt-microvm contributors
;;
;; Host-side unix-socket transport for jolt-microvm streaming sessions.
;;
;; jolt-lang has no unix-domain java.net sockets, so the host end of a vsock
;; tunnel (jolt.libkrun/vsock-device :listen? true — libkrun binds `path` on
;; the host and tunnels host connections into the guest's AF_VSOCK listener)
;; is spoken directly over libc syscalls via jolt.ffi — the pattern
;; jolt.libkrun.input and the vsock feature tests use.
;;
;; The fd is set O_NONBLOCK, so every read()/write() below is a bounded poll.
;; A blocked foreign call cannot be woken by close() — that is what made the
;; vsock e2e hang on teardown — so close-session! flips a stop flag, these
;; poll loops answer EOF, the demux reader exits, and close-session! returns.
(ns jolt.microvm.stream.unix
  (:require [jolt.exec.client :as ec]
            [jolt.ffi :as ffi])
  (:import [java.io InputStream OutputStream]))

;;; ---------- libc ----------

(ffi/defcfn c-socket     "socket"     [:int :int :int] :int)
(ffi/defcfn c-connect    "connect"    [:int :pointer :int] :int)
(ffi/defcfn c-read       "read"       [:int :pointer :size_t] :ssize_t)
(ffi/defcfn c-write      "write"      [:int :pointer :size_t] :ssize_t)
(ffi/defcfn c-close      "close"      [:int] :int)
(ffi/defcfn c-fcntl      "fcntl"      [:int :int :int] :int)
(ffi/defcfn c-socketpair "socketpair" [:int :int :int :pointer] :int)
(ffi/defcfn c-errno-location "__errno_location" [] :pointer)

(defn- errno []
  (let [p (c-errno-location)]
    (when (pos? (or p 0)) (ffi/read p :int32 0))))

(def ^:private eagain 11)             ; EAGAIN/EWOULDBLOCK, Linux x86_64

(def ^:private af-unix 1)
(def ^:private sock-stream 1)
(def ^:private sockaddr-un-len 110)
(def ^:private f-setfl 4)
(def ^:private o-nonblock 2048)       ; Linux x86_64 O_NONBLOCK

(defn- sockaddr-un!
  "A sockaddr_un for path: sun_family AF_UNIX + the path bytes (no NUL)."
  [path]
  (let [b (.getBytes path "UTF-8")
        p (ffi/alloc sockaddr-un-len)]
    (ffi/write p :uint16 af-unix 0)
    (dotimes [i (alength b)] (ffi/write p :uint8 (aget b i) (+ 2 i)))
    p))

(defn socketpair!
  "A connected AF_UNIX SOCK_STREAM pair [fd-a fd-b] — the test seam for the
  stream adapters below (no VM, no libkrun)."
  []
  (let [fds (ffi/alloc 8)]
    (ffi/write fds :int32 0 0)
    (ffi/write fds :int32 0 4)
    (when (neg? (c-socketpair af-unix sock-stream 0 fds))
      (throw (ex-info "socketpair() failed" {})))
    [(ffi/read fds :int32 0) (ffi/read fds :int32 4)]))

;;; ---------- connect ----------

(defn unix-connect!
  "Connect to the unix path, retrying until timeout-ms, and answer the fd
  (O_NONBLOCK set). libkrun binds a :listen? tunnel path only once the VM
  realizes the device, and the tunnel drops a connection made before the
  guest is listening, so the WHOLE attempt retries: connect() answers 0 on
  success and a negative errno otherwise (ENOENT while the path is not bound
  yet, ECONNREFUSED while the guest has no listener)."
  [path & {:keys [timeout-ms] :or {timeout-ms 30000}}]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [fd (c-socket af-unix sock-stream 0)]
        (when (neg? fd) (throw (ex-info "socket() failed" {})))
        (let [rc (c-connect fd (sockaddr-un! path) sockaddr-un-len)]
          (if (not (neg? rc))
            (do (c-fcntl fd f-setfl o-nonblock) fd)
            (do (c-close fd)
                (if (< (System/currentTimeMillis) deadline)
                  (do (Thread/sleep 200) (recur))
                  (throw (ex-info "unix connect failed (tunnel unbound or guest not listening)"
                                  {:path path :timeout-ms timeout-ms}))))))))))

;;; ---------- stream adapters ----------

(defn unix-input-stream
  "An InputStream over a non-blocking unix fd. read() polls: a c-read fills
  an internal buffer, EAGAIN sleeps 2ms and retries, and stop? (or a real
  EOF, read()==0) answers -1. Never blocks inside a foreign call, so the
  demux reader it feeds can always be woken."
  [fd stop?]
  (let [buf (ffi/alloc 65536)
        chunk (byte-array 65536)
        n (atom 0)
        pos (atom 0)
        closed? (atom false)]
    (reify InputStream
      (read [this]
        (loop []
          (cond
            @stop? -1
            (< @pos @n)
            (let [b (aget chunk @pos)]
              (swap! pos inc)
              (bit-and 0xff b))
            :else
            (let [r (c-read fd buf 65536)]
              (cond
                (pos? r)
                (do (ffi/read-into! buf :byte chunk 0 0 r)
                    (reset! n r)
                    (reset! pos 0)
                    (recur))
                (zero? r) -1
                ;; EAGAIN is the only retryable error; anything else (EBADF
                ;; after close, ECONNRESET) is EOF — retrying would hang.
                (= eagain (errno)) (do (Thread/sleep 2) (recur))
                :else -1)))))
      (available [this] (- @n @pos))
      (read [this b off len]
        ;; InputStreamReader/StreamEncoder call this form: fill up to `len`
        ;; bytes of the caller's array, polling (never blocking inside a
        ;; foreign call). Answers -1 at EOF/stop, else the bytes read (>=1).
        (cond
          (zero? len) 0
          @stop? -1
          :else
          (let [got (atom 0)]
            (loop []
              (cond
                (>= @got len) nil
                @stop? nil
                (< @pos @n)
                (let [take-n (min (- len @got) (- @n @pos))]
                  (System/arraycopy chunk @pos b (+ off @got) take-n)
                  (swap! pos + take-n)
                  (swap! got + take-n)
                  (when (< @got len) (recur)))
                :else
                (let [r (c-read fd buf 65536)]
                  (cond
                    (pos? r)
                    (do (ffi/read-into! buf :byte chunk 0 0 r)
                        (reset! n r) (reset! pos 0)
                        (when (< @got len) (recur)))
                    (zero? r) nil
                    (= eagain (errno))
                    ;; InputStream contract: hand back what arrived rather than
                    ;; polling to fill `len` — waiting for a full buffer would
                    ;; strand a short response line behind an idle daemon (the
                    ;; multiplexed-session hang). Poll only for the first byte.
                    (if (pos? @got) nil (do (Thread/sleep 2) (recur)))
                    :else nil))))
            (let [g @got]
              (if (pos? g) g -1)))))
      (close [this]
        (when (compare-and-set! closed? false true)
          (reset! stop? true)
          (c-close fd))))))

(defn unix-output-stream
  "An OutputStream over a non-blocking unix fd. write() loops on EAGAIN (2ms
  poll) until the whole run is out; stop? ends it with an IOException so a
  writer blocked on a dead tunnel cannot spin. flush is a no-op (writes go
  straight to the fd); close flips stop? and closes the fd (guarded)."
  [fd stop?]
  (let [closed? (atom false)]
    (reify OutputStream
      (write [this b off len]
        (when (pos? len)
          (let [bytes (byte-array len)]
            (System/arraycopy b off bytes 0 len)
            (let [p (ffi/alloc len)
                  _ (ffi/write-bytes p bytes)
                  written (atom 0)]
              (while (< @written len)
                (when @stop?
                  (throw (java.io.IOException. "unix stream closed")))
                (let [w (c-write fd (+ p @written) (- len @written))]
                  (cond
                    (pos? w) (swap! written + w)
                    (zero? w) (throw (java.io.IOException. "write() returned 0"))
                    ;; EAGAIN = tunnel backpressure, keep polling; anything
                    ;; else (EPIPE, EBADF, ECONNRESET) is a dead tunnel.
                    (= eagain (errno)) (Thread/sleep 2)
                    :else (throw (java.io.IOException.
                                  (str "unix write failed (errno " (errno) ")"))))))))))
      (write [this one-byte]
        (.write this (byte-array [one-byte]) 0 1))
      (flush [this] nil)
      (close [this]
        (when (compare-and-set! closed? false true)
          (reset! stop? true)
          (c-close fd))))))

;;; ---------- session ----------

(defn unix-session!
  "Connect the unix tunnel at `path` (retried, see unix-connect!) and build a
  multiplexed jolt.exec.client session over it (open-session-on). The handle
  gains :fd, :stop? and :path; its close-session! flips the stop flag, closes
  the fd — waking the demux reader within one poll tick — and returns when
  the reader has exited, tearing every stream down guest-side."
  [path & {:keys [timeout-ms] :or {timeout-ms 30000}}]
  (let [fd (unix-connect! path :timeout-ms timeout-ms)
        stop? (atom false)
        closed? (atom false)
        sess (ec/open-session-on (java.io.BufferedReader. (java.io.InputStreamReader. (unix-input-stream fd stop?)))
                                 (java.io.BufferedWriter. (java.io.OutputStreamWriter. (unix-output-stream fd stop?)))
                                 (fn []
                                   (reset! stop? true)
                                   (when (compare-and-set! closed? false true)
                                     (c-close fd))))]
    (assoc sess :fd fd :stop? stop? :path path)))
