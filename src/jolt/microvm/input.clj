;; Input injection: the runner owns the virtio-input device; the host appends
;; one "type code value" line per event to the VM's keyboard/mouse file and
;; the runner's poller forwards it. Text keeps the boundary debuggable.
(ns jolt.microvm.input)

(def ^:private ev-syn 0)
(def ^:private ev-key 1)
(def ^:private ev-abs 3)
(def ^:private syn-report 0)
(def ^:private btn-touch 0x14a)
(def ^:private abs-x 0)
(def ^:private abs-y 1)

(defn- append-input-event! [path type code value]
  (with-open [w (java.io.FileOutputStream. path true)]
    (.write w (.getBytes (str type " " code " " value "\n") "UTF-8"))))

(defn send-event!
  "Enqueue one Linux input event for the VM's virtual keyboard (requires the
  VM to have been started with :keyboard). :type :code :value are integers —
  e.g. EV_KEY=1, EV_SYN=0. Returns true when the VM has a keyboard."
  [vm {:keys [type code value]}]
  (when-let [path (get-in vm [:keyboard :path])]
    (append-input-event! path (long type) (long code) (long value))
    true))

(defn send-key!
  "Press (pressed? -> value 1) or release (value 0) a Linux key code on the
  VM's virtual keyboard, plus a trailing EV_SYN/SYN_REPORT — the same shape as
  jolt.libkrun.input/send-key!."
  [vm code pressed?]
  (send-event! vm {:type ev-key :code code :value (if pressed? 1 0)})
  (send-event! vm {:type ev-syn :code syn-report :value 0}))

(defn send-mouse-event!
  "Enqueue one Linux input event for the VM's virtual touchscreen/mouse
  (requires the VM to have been started with :mouse). :type :code :value are
  integers — e.g. EV_KEY/BTN_TOUCH, EV_ABS/ABS_X, EV_SYN/SYN_REPORT. Returns
  true when the VM has a mouse."
  [vm {:keys [type code value]}]
  (when-let [path (get-in vm [:mouse :path])]
    (append-input-event! path (long type) (long code) (long value))
    true))
