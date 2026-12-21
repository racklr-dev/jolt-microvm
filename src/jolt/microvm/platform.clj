;; jolt.microvm.platform — one home for host-platform facts: OS detection,
;; PATH scanning, executable checks, library-path env keys, and the session
;; prefix for runner spawn. Everything else branches through this instead of
;; re-reading os.name in five namespaces.
(ns jolt.microvm.platform
  (:require [clojure.string :as str])
  (:import [java.io File]
           [java.nio.file Files]))

(defn- path-list-sep [] (System/getProperty "path.separator"))

(defn os-name [] (str/lower-case (or (System/getProperty "os.name") "")))
(defn windows? [] (str/includes? (os-name) "win"))
(defn macos? [] (str/includes? (os-name) "mac"))
(defn linux? [] (and (not (windows?)) (not (macos?))))
(defn host-os [] (cond (windows?) :windows (macos?) :macos :else :linux))

(defn path-sep [] File/separator)

(defn path-list []
  (str/split (or (System/getenv "PATH") "")
             (re-pattern (java.util.regex.Pattern/quote (path-list-sep)))))

(defn executable? [^File f]
  (and (.isFile f)
       (or (windows?) (Files/isExecutable (.toPath f)))))

(defn which [cmd]
  (let [cmd (if (windows?)
              (str/replace cmd #"(?i)\.(exe|cmd|bat|com)$" "")
              cmd)
        names (if (windows?)
                (mapv #(str cmd %)
                      (str/split (or (System/getenv "PATHEXT")
                                     ".EXE;.CMD;.BAT;.COM") #";"))
                [cmd])]
    (some (fn [dir]
            (some (fn [nm]
                    (let [f (File. (str dir File/separator nm))]
                      (when (executable? f) (.getAbsolutePath f))))
                  names))
          (path-list))))

(defn temp-dir [] (System/getProperty "java.io.tmpdir"))

(defn posix-perms? [] (not (windows?)))

(defn lib-path-key []
  (cond (windows?) "PATH"
        (macos?) "DYLD_FALLBACK_LIBRARY_PATH"
        :else "LD_LIBRARY_PATH"))

(defn prepend-lib-path! [^java.util.Map env dir]
  (let [k (lib-path-key)
        old (.get env k)]
    (.put env k (str dir (when (seq old) (str (path-list-sep) old))))))

(defn session-prefix
  "argv prefix that puts the runner in its own session/process group.
  Linux: setsid(1) when present. macOS: no setsid(1), so perl's POSIX::setsid.
  Windows: none (ProcessBuilder already isolates)."
  []
  (cond
    (and (linux?) (which "setsid")) ["setsid"]
    (macos?) ["/usr/bin/perl" "-MPOSIX" "-e" "POSIX::setsid(); exec @ARGV" "--"]
    :else []))

(defn ssh-path [p]
  (if (windows?) (str/replace p "\\" "/") p))
