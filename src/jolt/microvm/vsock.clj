;; vsock option shaping for start!/run-image!/the CLI. Pure data: this namespace
;; turns the user-facing :vsock opts (and the CLI's --vsock HOST_PATH:PORT
;; strings) into the JSON cfg fragment the runner subprocess carries, and back
;; out of the cfg into jolt.libkrun/vsock-device's opts. The FFI and the libkrun
;; semantics live in jolt-libkrun; nothing here touches a socket.
;;
;; The two directions (see jolt.libkrun/vsock-device):
;;   listen? false — HOST -> GUEST: guest connects to (VMADDR_CID_HOST=2, port)
;;                  and libkrun dials the host unix socket (microsandbox's
;;                  --vsock HOST_PATH:PORT shape)
;;   listen? true  — GUEST -> HOST: libkrun binds the unix path on the host and
;;                  tunnels host connections to the guest's vsock listener
(ns jolt.microvm.vsock
  (:require [clojure.string :as str]))

(def ^:private max-port 4294967295)

(defn- valid-port? [p]
  (and (integer? p) (pos? p) (<= p max-port)))

(defn- valid-path? [p]
  (and (string? p) (seq p)))

(defn normalize-unix-port
  "One :unix-ports entry, from any accepted shape, to the runner cfg map
  {\"port\" N \"path\" P \"listen\" bool}. Accepted shapes:
    {:port N :path P :listen? bool}  full form (:listen? defaults false)
    [N P]                            pair (exposes the host socket)
    {N P}                            one-entry map (exposes the host socket)
  Throws ex-info on a non-positive port or a blank path."
  [spec]
  (let [{:keys [port path listen?]}
        (cond
          (and (map? spec) (contains? spec :port)) spec
          (and (map? spec) (= 1 (count spec)))     (let [[p th] (first spec)] {:port p :path th})
          (and (sequential? spec) (= 2 (count spec))) {:port (nth spec 0) :path (nth spec 1)}
          :else (throw (ex-info "bad :unix-ports entry (want {:port :path :listen?}, [port path] or {port path})"
                                {:spec spec})))]
    (when-not (valid-port? port)
      (throw (ex-info "vsock port must be a positive integer" {:port port})))
    (when-not (valid-path? path)
      (throw (ex-info "vsock unix tunnel needs a host socket path" {:path path})))
    {"port" (int port) "path" path "listen" (boolean listen?)}))

(defn parse-vsock-arg
  "CLI --vsock argument to a :unix-ports entry.
    \"HOST_PATH:PORT\"          expose the host unix socket at guest vsock port
    \"HOST_PATH:PORT:listen\"   (or :tunnel/:true/1) instead bind HOST_PATH on
                               the host and tunnel to the guest's listener.
  The port is the last numeric token before an optional direction flag; a path
  may itself contain colons (everything before the port is the path)."
  [s]
  (let [parts (str/split s #":")
        n (count parts)
        last-tok (str/trim (last parts))
        numeric? (try (do (Long/parseLong last-tok) true) (catch Exception _ false))
        [path-toks port-tok flag-tok]
        (if numeric?
          [(butlast parts) last-tok nil]
          (if (< n 3)
            [(butlast (butlast parts)) (last parts) nil]
            [(butlast (butlast parts)) (nth parts (- n 2)) (last parts)]))
        path (str/join ":" path-toks)
        port (try (Long/parseLong (str/trim port-tok)) (catch Exception _ nil))]
    (when (< n 2)
      (throw (ex-info "--vsock needs HOST_PATH:PORT[:listen]" {:arg s})))
    (when-not (and (valid-port? port) (valid-path? path))
      (throw (ex-info "--vsock needs HOST_PATH:PORT[:listen]" {:arg s})))
    {:port port :path path
     :listen? (contains? #{"listen" "tunnel" "true" "1"} (str/lower-case (or flag-tok "")))}))

(defn- valid-forward? [f]
  (and (string? f) (re-find #"^[0-9]+:[0-9]+$" f)))

(defn normalize
  "The start!/run-image! :vsock opts map to the runner cfg fragment, or nil
  when vsock is absent/false (the common case — no vsock device):
    {:cid N                    guest CID (default 3)
     :tsi-features N           TSI bitmask (default 0; jolt.libkrun constants)
     :unix-ports [spec ...]    host unix tunnels (see normalize-unix-port)
     :port-forwards ['g:h']    static vsock port forwards
     :proxy-limit N}           max concurrent proxied connections"
  [vsock]
  (when (and vsock (not= false vsock))
    (when-not (map? vsock)
      (throw (ex-info ":vsock must be a map (or a CLI --vsock entry vector)" {:vsock vsock})))
    (let [fwd (vec (or (:port-forwards vsock) []))]
      (doseq [f fwd]
        (when-not (valid-forward? f)
          (throw (ex-info "vsock port forward must be a 'guest:host' port pair string" {:forward f}))))
      {"cid" (int (or (:cid vsock) 3))
       "tsi_features" (int (or (:tsi-features vsock) 0))
       "unix_ports" (mapv normalize-unix-port (:unix-ports vsock []))
       "port_forwards" fwd
       "proxy_limit" (when-let [l (:proxy-limit vsock)] (int l))})))

(defn from-cfg
  "The runner cfg fragment back to jolt.libkrun/vsock-device opts (the runner
  subprocess calls boot! with these). nil stays nil."
  [m]
  (when m
    {:cid (int (get m "cid" 3))
     :tsi-features (int (get m "tsi_features" 0))
     :unix-ports (mapv (fn [p] {:port (int (get p "port"))
                                :path (get p "path")
                                :listen? (boolean (get p "listen"))})
                       (get m "unix_ports"))
     :port-forwards (vec (get m "port_forwards"))
     :proxy-limit (when-let [l (get m "proxy_limit")] (int l))}))
