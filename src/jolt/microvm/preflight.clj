;; Pre-flight dependency check: one report of whether this host can boot a
;; libkrun microVM (libkrun/libkrunfw, KVM/hypervisor, ssh, sudo, jolt bin).
;; start!/run-image!/start-daemon! gate on it so a missing dep fails fast with
;; a fix hint instead of a libkrun crash.
(ns jolt.microvm.preflight
  (:require [jolt.microvm.host :as host]
            [jolt.libkrun.probe :as probe]
            [clojure.string :as str]))

(defn check!
  "Pre-flight dependency check for jolt-microvm. Returns
  {:ok? boolean :results [{:name :status :message :fix}]} with
  :status in :ok/:warn/:error. Call it directly for a report, or let start!
  do it and throw on :error."
  ([] (check! {}))
  ([opts]
   (let [{:keys [mode]} opts
         exec-only? (= mode :exec)
        lk (probe/find-libkrun)
        lkfw (probe/find-libkrunfw)
        os (probe/host-os)
        win? (= os :windows)
        macos? (= os :macos)
        hv-ok (probe/hypervisor-available?)
        kvm-present (probe/kvm-present?)
        kvm-writable (probe/kvm-available?)
        ssh (host/which "ssh")
        keygen (host/which "ssh-keygen")
        sudo (host/which "sudo")
        jolt (or (System/getenv "JOLT_BIN")
                 (str (System/getProperty "user.home") "/.local/bin/jolt"))
        results
        [{:name :libkrun :status (if lk :ok :error)
          :message (or lk "libkrun shared library not found")
          :fix (when-not lk
                 (cond macos?
                       "brew tap libkrun/krun && brew trust libkrun/krun && brew install libkrun libkrunfw"
                       win?
                       "build libkrun for Windows (cargo) and put libkrun.dll/libkrunfw.dll on PATH"
                       :else
                       "install libkrun (dnf/apt) or build from source"))}
         {:name :libkrunfw :status (if lkfw :ok :error)
          :message (or lkfw "libkrunfw shared library not found")
          :fix (when-not lkfw
                 (if macos?
                   "brew tap libkrun/krun && brew trust libkrun/krun && brew install libkrun libkrunfw"
                   "install libkrunfw (same package as libkrun on most distros)"))}
         {:name (cond macos? :hypervisor win? :whp :else :kvm)
          :status (cond
                    macos? (if hv-ok :ok :error)
                    win? (if hv-ok :ok :error)
                    (not kvm-present) :error
                    kvm-writable :ok
                    :else :error)
          :message (cond
                     macos? (if hv-ok
                              "Hypervisor.framework available"
                              "Hypervisor.framework not available (kern.hv_support=0)")
                     win? (if hv-ok
                            "Windows Hypervisor Platform available"
                            "Windows Hypervisor Platform not available")
                     (not kvm-present) "/dev/kvm not present"
                     kvm-writable "/dev/kvm read+write ok"
                     :else "/dev/kvm exists but is not writable")
          :fix (cond
                 macos? (when-not hv-ok "Hypervisor.framework requires Apple Silicon hardware")
                 win? (when-not hv-ok
                        "Enable-WindowsOptionalFeature -Online -FeatureName HypervisorPlatform -All; then reboot (Windows x64, WHP-capable hardware)")
                 (not kvm-present) "enable KVM in BIOS/host and load the kvm module"
                 :else "add your user to the kvm group: sudo usermod -aG kvm $USER, then log out and back in")}
         {:name :ssh :status (if ssh :ok :error)
          :message (or ssh "openssh client not found")
          :fix (when-not ssh "install openssh-client")}
         {:name :ssh-keygen :status (if keygen :ok :error)
          :message (or keygen "ssh-keygen not found")
          :fix (when-not keygen "install openssh-client")}
         {:name :sudo :status (if sudo :ok :warn)
          :message (or sudo "sudo not found (needed only to auto-seed alpine sshd)")
          :fix (when-not sudo "install sudo, or pre-seed sshd into the cached base yourself")}
         {:name :jolt-bin :status (if (.exists (java.io.File. jolt)) :ok :error)
          :message (if (.exists (java.io.File. jolt)) jolt (str "jolt binary not at " jolt))
          :fix (if-not (.exists (java.io.File. jolt))
                 "set JOLT_BIN to the jolt binary (the runner is spawned as a jolt subprocess)" nil)}]
        results (vec (remove #(and exec-only? (contains? #{:ssh :ssh-keygen :sudo} (:name %))) results))
        ok? (every? #(not= :error (:status %)) results)]
    {:ok? ok? :results results})))

(defn check-or-throw!
  []
  (let [{:keys [ok? results]} (check!)]
    (when-not ok?
      (let [errors (filter #(= :error (:status %)) results)]
        (throw (ex-info
                (str "jolt-microvm pre-flight failed: "
                     (str/join " | "
                               (map #(str (name (:name %)) " — " (:message %)
                                          (when (:fix %) (str " [fix: " (:fix %) "]")))
                                    errors)))
                {:check-results results}))))))

;; -- ssh ---------------------------------------------------------------------
