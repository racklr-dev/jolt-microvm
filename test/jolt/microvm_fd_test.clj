(ns jolt.microvm-fd-test
  (:require [jolt.microvm :as vm]))

(let [v (vm/start! {:image "alpine:3.20" :memory-mib 512 :project-dir "/home/jm/projects/jolt/jolt-microvm"})
      sd (:rootfs v)
      ed (:ssh-dir v)
      hd (:host-dir v)]
  (println "SESSION-DIR" sd)
  (println "SSH-DIR" ed)
  (println "HOST-DIR" hd)
  (println "ULIMIT-IN-GUEST" (pr-str (:stdout (vm/exec v "ulimit -n"))))
  (println "ULIMIT-HARD-IN-GUEST" (pr-str (:stdout (vm/exec v "ulimit -Hn"))))
  (vm/stop! v)
  (println "SESSION-EXISTS-AFTER-STOP" (.exists (java.io.File. ^String sd)))
  (println "SSH-DIR-EXISTS-AFTER-STOP" (.exists (java.io.File. ^String ed)))
  (println "HOST-DIR-EXISTS-AFTER-STOP" (.exists (java.io.File. ^String hd)))
  (println "DONE"))
