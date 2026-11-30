;; Integration: start! a debian:12-slim VM (ANY docker tag), which must seed
;; openssh-server via apt (not apk), boot, exec over SSH, workspace round-trip.
(ns jolt.test.debian-boot
  (:require [jolt.microvm :as vm]
            [clojure.string :as str]
            [clojure.java.shell :as shell]))

(def cache "/tmp/jolt-debian-boot-cache")
(def workspace "/tmp/jolt-debian-boot-workspace")

(shell/sh "sudo" "rm" "-rf" "--" cache)
(shell/sh "rm" "-rf" "--" workspace)
(.mkdirs (java.io.File. workspace))

(println "start! debian:12-slim (seeds openssh-server via apt) ...")
(def v (vm/start! {:image "debian:12-slim"
                   :cache-dir cache
                   :workspace workspace
                   :cpus 2 :memory-mib 512
                   :project-dir (System/getProperty "user.dir")}))

(assert (= "sandbox\n" (:stdout (vm/exec v "whoami"))))
(assert (str/includes? (:stdout (vm/exec v "cat /etc/os-release")) "debian")
        "guest should be debian")
(assert (zero? (:exit (vm/exec v "echo round-trip > /workspace/from-vm.txt"))))
(assert (= "round-trip\n" (slurp (str workspace "/from-vm.txt"))))

(vm/stop! v)
(println "debian boot: apt-seed + boot + ssh exec + workspace round-trip OK")