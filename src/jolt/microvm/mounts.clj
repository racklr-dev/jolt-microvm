;; Mount normalization: turn the flexible :mounts shapes (map, vector of
;; specs, host->guest pairs) into one canonical vector, always with the
;; workspace first, and reject any mount that would cover a protected guest
;; path the warm VM's boot/exec depends on.
(ns jolt.microvm.mounts
  (:require [clojure.string :as str]))

(defn- mount-readonly?
  "Coerce a mount entry's mode to a boolean read-only flag. The entry may carry
  :readonly? (boolean), :ro (boolean), or :mode (\"ro\"/\"rw\" or :ro/:rw);
  default false (read-write)."
  [m]
  (let [v (or (:readonly? m) (:ro m) (:mode m))]
    (cond
      (nil? v) false
      (boolean? v) v
      (contains? #{"ro" :ro} v) true
      (contains? #{"rw" :rw} v) false
      :else (throw (ex-info "mount mode must be :ro or :rw" {:mount m :mode v})))))

(def ^:private protected-guest-paths
  "Guest paths the warm VM's boot/exec depends on; a mount must not equal or
  ancestor them (mounting /home/sandbox would hide .ssh/authorized_keys and
  make every ssh exec fail)."
  ["/workspace" "/home/sandbox/.ssh" "/run" "/var/empty"])

(defn- path-ancestor?
  "True when prefix is an ancestor path of p (or equal)."
  [prefix p]
  (or (= (str prefix) (str p))
      (let [prefix (if (str/ends-with? prefix "/") prefix (str prefix "/"))]
        (str/starts-with? p prefix))))

(defn- protected-mount?
  "True when mounting at guest path g would cover a protected path."
  [g]
  (let [g (str g)]
    (boolean (some #(path-ancestor? g %) protected-guest-paths))))

(defn normalize-mounts
  "Normalize :mounts to [{:tag :host :guest :readonly?} ...], always including
  the workspace mount first (tag workspace, read-write). The workspace mounts at
  workspace-guest (default /workspace), so a host cwd can be mounted at its own
  absolute path and pwd in the guest shows the host path."
  [workspace mounts workspace-guest & [extra]]
  (let [user (cond
               (nil? mounts) []
               (map? mounts)
               (if (and (:host mounts) (:guest mounts))
                 [mounts]
                 (mapv (fn [[h g]] {:host h :guest g}) mounts))
               (sequential? mounts)
               (mapv (fn [m]
                       (cond
                         (map? m) m
                         (sequential? m)
                         (let [[h g mode] m]
                           (cond-> {:host h :guest g}
                             mode (assoc :mode mode)))
                         :else (throw (ex-info "bad mount entry" {:mount m}))))
                     mounts)
               :else (throw (ex-info ":mounts must be a map or vector" {:mounts mounts})))
        tagged (mapv (fn [i m]
                       (let [h (:host m) g (:guest m) ro (mount-readonly? m)]
                         (when-not (and h g)
                           (throw (ex-info "mount needs :host and :guest" {:mount m})))
                         (when (protected-mount? g)
                           (throw (ex-info (str "mount guest path " (pr-str g)
                                                " would clobber a protected sandbox path"
                                                " (sshd home/.ssh, /workspace, /run, /var/empty)")
                                            {:mount m})))
                         (cond-> {:tag (or (:tag m) (str "mnt" i)) :host h :guest g}
                           ro (assoc :readonly? true))))
                     (range) user)]
    (into [{:tag "workspace" :host workspace :guest (or workspace-guest "/workspace")}]
          (concat (or extra []) tagged))))

;; -- networking helpers ------------------------------------------------------
