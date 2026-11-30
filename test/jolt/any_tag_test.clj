;; jolt-microvm any-docker-tag support: unit checks for package-manager
;; detection + sshd package mapping + installed? db reads. No network, no KVM.
(ns jolt.test.any-tag
  (:require [jolt.microvm.rootfs :as r]
            [clojure.java.shell :as shell]))

(def tmp "/tmp/jolt-any-tag-unit")
(shell/sh "rm" "-rf" "--" tmp)

(defn mk! [& rels]
  (doseq [rel rels]
    (let [f (java.io.File. (str tmp rel))]
      (.mkdirs (.getParentFile f))
      (.createNewFile f))))

;; alpine: /sbin/apk + musl + apk db
(mk! "/alpine/sbin/apk" "/alpine/lib/apk/db/installed")
;; debian: /usr/bin/apt-get + dpkg status
(mk! "/debian/usr/bin/apt-get" "/debian/var/lib/dpkg/status")
(spit (str tmp "/debian/var/lib/dpkg/status")
      "Package: libc6\nStatus: install ok installed\n\nPackage: openssh-server\nStatus: install ok installed\n")
;; fedora: /usr/bin/dnf
(mk! "/fedora/usr/bin/dnf")
;; distroless: nothing
(mk! "/distroless/bin/sh")
;; image that already ships sshd
(mk! "/withsshd/usr/sbin/sshd")

(assert (= :apk (r/package-manager (str tmp "/alpine"))))
(assert (= :apt (r/package-manager (str tmp "/debian"))))
(assert (= :dnf (r/package-manager (str tmp "/fedora"))))
(assert (nil? (r/package-manager (str tmp "/distroless"))))

(assert (= "/usr/sbin/sshd" (r/sshd-path (str tmp "/withsshd"))))
(assert (nil? (r/sshd-path (str tmp "/alpine"))))

(assert (= "openssh" (r/sshd-package :apk)))
(assert (= "openssh-server" (r/sshd-package :apt)))
(assert (= "openssh-server" (r/sshd-package :dnf)))
(assert (= "openssh-server" (r/sshd-package :yum)))
(assert (nil? (r/sshd-package nil)))

(assert (r/package-installed? (str tmp "/debian") :apt "openssh-server"))
(assert (not (r/package-installed? (str tmp "/debian") :apt "curl")))
(assert (not (r/package-installed? (str tmp "/fedora") :dnf "openssh-server")) ; dnf: always re-run (idempotent)
)

(shell/sh "rm" "-rf" "--" tmp)
(println "any-tag unit: package-manager + sshd-package + package-installed? OK")