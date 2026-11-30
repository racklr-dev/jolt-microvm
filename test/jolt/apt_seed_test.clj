;; Integration: pull debian:12-slim (ANY docker tag) and seed openssh-server
;; through the image's own apt-get via chroot — no alpine, no buildah/docker.
(ns jolt.test.apt-seed
  (:require [jolt.microvm.rootfs :as r]
            [clojure.java.shell :as shell]))

(def cache "/tmp/jolt-apt-seed")
(shell/sh "sudo" "rm" "-rf" "--" cache)

(println "pulling debian:12-slim ...")
(def base (r/base! "debian:12-slim" cache))
(println "base:" base)

(assert (= :apt (r/package-manager base))
        (str "expected :apt, got " (r/package-manager base)))
(assert (nil? (r/sshd-path base)) "debian:12-slim should not ship sshd")

(println "seeding openssh-server via chroot apt-get ...")
(r/install-apt-packages! base "openssh-server")

(assert (r/sshd-path base) "sshd not found after apt install")
(assert (r/package-installed? base :apt "openssh-server"))
(assert (not (.exists (java.io.File. (str base "/usr/sbin/policy-rc.d"))))
        "policy-rc.d should be removed")
(println "apt seed: debian:12-slim + openssh-server OK; sshd at" (r/sshd-path base))