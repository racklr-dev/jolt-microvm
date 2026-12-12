;; jolt.microvm.dev-env — the devShell's own runtime environment, pulled out of
;; a nix print-dev-env script once at resolve time so exec can export it
;; statically per command.
;;
;; A print-dev-env script carries two unrelated kinds of variable. Its
;; top-level `export NAME=value` lines are nix build scaffolding (compiler
;; wrappers, builder, phases, buildInputs), host-bound values (out, NIX_LDFLAGS,
;; HOST_PATH) and a TMPDIR that dies with the host shell. The variables a
;; devShell means a child process to inherit live in its shellHook, which the
;; script evals on its last line. Exporting the first kind would drag host
;; paths into the guest, and sourcing the whole script per exec is what the
;; static PATH export exists to avoid. This namespace takes only the second,
;; so a var like JOLT_CEDAR_LIB reaches every exec.
(ns jolt.microvm.dev-env
  (:require [clojure.string :as str]))

(def ^:private skip-vars
  "Names a guest exec must not carry. The loader paths point at nix glibc libs,
  which musl guest binaries (curl, git, ssh) cannot relocate against, and PATH
  is built by exec itself so the guest's /bin:/usr/bin stay on it."
  #{"LD_LIBRARY_PATH" "DYLD_LIBRARY_PATH" "DYLD_FALLBACK_LIBRARY_PATH" "PATH"})

(defn- skip-var?
  [n]
  (contains? skip-vars n))

;; nix writes the hook as a single-quoted assignment whose body may span lines
;; and spells an embedded quote as the four-character escape '\''
(def ^:private shell-hook-re
  #"shellHook='((?:'\\''|[^'])*)'")

(defn- shell-hook
  "The shellHook body of a print-dev-env script, or \"\" when it has none. The
  last shellHook assignment wins."
  [script]
  (let [m (last (re-seq shell-hook-re script))]
    (if m
      (str/replace (second m) #"'\\''" "'")
      "")))

(def ^:private export-line-re
  #"(?m)^export ([A-Za-z_][A-Za-z0-9_]*)=(.*)$")

(defn- hook-exports
  "The variables a shellHook body exports, as [[name value] ...] in order. The
  loader paths and PATH are dropped (see skip-vars). A name exported twice
  appears twice and the shell's last export wins."
  [hook]
  (keep (fn [[_ n v]] (when-not (skip-var? n) [n v]))
        (re-seq export-line-re hook)))

(def ^:private bare-re
  #"[A-Za-z0-9_./:+${}=-]*")

(defn- quote-value
  "A value with no shell metacharacters is emitted bare so a ${VAR:+:$VAR} tail
  still expands; anything else is single-quoted and stays literal."
  [v]
  (let [s (str v)]
    (if (re-matches bare-re s)
      s
      (str "'" (str/replace s "'" "'\\''") "'"))))

(defn export-lines
  "Shell export lines for script-exports output, ready to join with \" && \"."
  [pairs]
  (mapv (fn [[n v]] (str "export " n "=" (quote-value v))) pairs))

(defn script-exports
  "The devShell environment a guest exec should carry, taken from a
  print-dev-env script. Empty for a devShell with no shellHook."
  [script]
  (vec (hook-exports (shell-hook script))))
