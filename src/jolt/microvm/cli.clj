;; Command-line entry point for jolt-microvm.
;;   jolt run -m jolt.microvm.cli check
;;   jolt run -m jolt.microvm.cli exec alpine:3.20 uname -a
;;   jolt run -m jolt.microvm.cli run  alpine:3.20 python3 -c 'print(42)'
;;   jolt run -m jolt.microvm.cli shell alpine:3.20
;;   jolt run -m jolt.microvm.cli install alpine:3.20 python3 nodejs
;;   jolt run -m jolt.microvm.cli snapshots alpine:3.20
;;   jolt run -m jolt.microvm.cli exec --vsock /run/agent.sock:100 alpine:3.20 uname -a
;;
;; --vsock HOST_PATH:PORT exposes a host unix socket to the guest at a vsock
;; port (the guest connects to (VMADDR_CID_HOST=2, PORT)); appending :listen
;; reverses the direction — the host path is bound here and connections to it
;; are tunneled to the guest's vsock listener (see jolt.microvm.vsock).
(ns jolt.microvm.cli
  (:require [jolt.microvm :as vm]
            [jolt.microvm.vsock :as vsock]
            [clojure.string :as str]))

(defn- usage []
  (println "jolt.microvm.cli — run commands in an OCI microVM")
  (println "  check                    print the dependency check")
  (println "  exec IMAGE CMD...        boot, run CMD, stream output, exit with its code")
  (println "  run IMAGE CMD...         like exec, but a nonzero exit throws")
  (println "  shell IMAGE              boot and attach an interactive shell")
  (println "  install IMAGE PKG...     apk-install packages into the cached base")
  (println "  snapshots IMAGE          list saved snapshots")
  (println "  --vsock HOST_PATH:PORT   expose the host unix socket to the guest at a")
  (println "                          vsock port; append :listen to bind the host")
  (println "                          path and tunnel to the guest's listener")
  (println "                          (repeatable; usable with exec/run/shell)")
  (System/exit 1))

(defn- extract-vsock
  "Pull --vsock HOST_PATH:PORT[:listen] pairs out of args (repeatable, anywhere
  in the argument vector), returning [vsock-opts remaining-args] so the
  subcommand never sees the flag tokens."
  [args]
  (loop [xs args acc [] rest-args []]
    (cond
      (empty? xs) [(when (seq acc) {:vsock {:unix-ports acc}}) rest-args]
      (and (>= (count xs) 2) (= "--vsock" (first xs)))
      (recur (rest (rest xs)) (conj acc (vsock/parse-vsock-arg (second xs))) rest-args)
      :else (recur (rest xs) acc (conj rest-args (first xs)))))
)

(defn- opts [image & [vsock-opts]]
  (merge {:image image :project-dir (System/getProperty "user.dir")} vsock-opts))

(defn- emit! [r]
  (print (:stdout r)) (flush)
  (binding [*out* *err*] (print (:stderr r)) (flush)))

(defn -main [& args]
  (let [[vsock-opts args] (extract-vsock args)]
    (case (first args)
      "check"
      (do (prn (vm/check!)) (System/exit 0))

      "exec"
      (let [[image & cmd] (rest args)]
        (when-not image (usage))
        (let [v (vm/start! (opts image vsock-opts))
              r (vm/exec v (str/join " " cmd))]
          (emit! r)
          (vm/stop! v)
          (System/exit (:exit r))))

      "run"
      (let [[image & cmd] (rest args)]
        (when-not image (usage))
        (let [v (vm/start! (opts image vsock-opts))]
          (try
            (emit! (vm/exec! v (str/join " " cmd)))
            (System/exit 0)
            (finally (vm/stop! v)))))

      "shell"
      (let [image (second args)]
        (when-not image (usage))
        (let [v (vm/start! (opts image vsock-opts))]
          (try
            (vm/attach! v)
            (finally (vm/stop! v)))
          (System/exit 0)))

      "install"
      (let [[image & pkgs] (rest args)]
        (when-not (and image (seq pkgs)) (usage))
        (vm/install-image! image (vec pkgs))
        (println "installed into cached base:" (str/join ", " pkgs))
        (System/exit 0))

      "snapshots"
      (let [image (second args)]
        (when-not image (usage))
        (let [v (vm/start! (opts image vsock-opts))]
          (try
            (prn (vm/list-snapshots v))
            (finally (vm/stop! v)))
          (System/exit 0)))

      (usage))))
