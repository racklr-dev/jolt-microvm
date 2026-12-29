;; jolt.microvm.desktop — tiny alpine X11/Wayland desktops on virtio-gpu.
;;
;; The guest renders to libkrun's virtio-gpu scanout through the DRM KMS
;; device (/dev/dri/card0) instead of headless Xvfb/wayvnc-over-VNC. The host
;; side of the scanout is a libkrun display backend that writes each presented
;; frame to a PPM file (see jolt.microvm/start!'s :display opt), so the bench
;; reads frames natively — no x11vnc/wayvnc, no gvncviewer, no RFB decode.
;;
;; The X server (and sway's DRM backend) run as root inside the disposable
;; guest: rootless Xorg still wants /dev/tty0 for its VT, and a virtio-gpu
;; scanout guest has no VT. exec's :root? ssh's in as root via a key injected
;; into /root/.ssh/authorized_keys (StrictModes=no already set on the guest
;; sshd). Apps then render onto the scanout as root too — fine for a warp VM.
;; X11 uses the modesetting driver (bundled in Alpine's xorg-server package).
(ns jolt.microvm.desktop
  (:require [jolt.microvm :as vm]
            [clojure.string :as str]))

(def profiles
  "apk packages that make up each desktop profile (Alpine 3.20)."
  ;; xorg-server lives in the community repo (already enabled in the alpine base)
  ;; and bundles the modesetting driver (p:xf86-video-modesetting), but NOT
  ;; the mesa DRI drivers — without them glamor can't init (dlopen
  ;; swrast_dri.so fails) and the X server paints an all-black scanout. Add
  ;; mesa-dri-gallium (swrast/kms_swrast/virtio_gpu DRI) so glamor renders.
  ;; xf86-input-libinput is the X input driver (keyboard + pointer); without it
  ;; Xorg has no input driver and the virtio-input keyboard/touchscreen never
  ;; reach xterm/openbox (the devices enumerate in the kernel, but nothing
  ;; consumes them). It is what Alpine's setup-xorg-base installs.
  {:x11     ["xorg-server" "xf86-input-libinput" "libinput" "eudev" "openbox" "xterm" "font-noto" "font-misc-misc" "xeyes" "mesa-dri-gallium"]
   :wayland ["seatd" "sway" "swaybg" "xwayland" "foot" "font-dejavu" "eudev" "libinput"]
  ;; XFCE4 on the same virtio-gpu scanout: the x11 base (Xorg modesetting +
  ;; libinput + udev) plus xfce4 itself. startxfce4 runs as root like Xorg.
  :xfce    ["xorg-server" "xf86-input-libinput" "libinput" "eudev" "xfce4" "xfce4-terminal" "xterm" "dbus" "font-noto" "font-misc-misc" "mesa-dri-gallium"]})

(defn profile
  "Return the apk package list for a desktop profile keyword."
  [k]
  (or (get profiles k)
      (throw (ex-info "unknown desktop profile" {:profile k :known (keys profiles)}))))

(def ^:private x11-script
  "mkdir -p /tmp/.X11-unix
chmod 1777 /tmp/.X11-unix
# Enumerate input devices for Xorg's config/udev backend. The virtio-input
# keyboard/touchscreen land in /dev/input/event*, but Xorg only sees them when
# udevd is running (busybox mdev is not enough). Start it, re-trigger, settle.
udevd --daemon 2>/dev/null || true
udevadm trigger 2>/dev/null || true
udevadm settle --timeout=5 2>/dev/null || true
setsid /usr/libexec/Xorg :0 -noreset -novtswitch -nolisten tcp -logfile /tmp/Xorg.0.log >/tmp/xorg.log 2>&1 &
i=0
while [ $i -lt 30 ]; do [ -S /tmp/.X11-unix/X0 ] && break; sleep 1; i=$((i+1)); done
if [ ! -S /tmp/.X11-unix/X0 ]; then cat /tmp/xorg.log >&2; exit 1; fi
setsid sh -c 'DISPLAY=:0 openbox' >/tmp/openbox.log 2>&1 &
# openbox must be up before xterm maps, or xterm never gets focus and host
# keystrokes reach no window (the unusable default guest). Wait for it.
i=0; while [ $i -lt 20 ] && ! pgrep -x openbox >/dev/null 2>&1; do sleep 1; i=$((i+1)); done
sleep 1
# a large, centered terminal: an obvious focused target for host mouse/keyboard
setsid sh -c 'DISPLAY=:0 xterm -geometry 90x28+200+120' >/tmp/xterm.log 2>&1 &
# let it map and take focus before we declare the desktop ready
sleep 2
echo x11-ready")

(def ^:private wayland-script
  "mkdir -p /tmp/xdg
chmod 700 /tmp/xdg
setsid seatd >/tmp/seatd.log 2>&1 &
i=0
while [ $i -lt 10 ]; do [ -S /run/seatd.sock ] && break; sleep 1; i=$((i+1)); done
cat >/tmp/sway.conf <<'EOF'
output * {
  bg #000000 solid_color
}
exec foot
EOF
# Enumerate input devices for sway's libinput backend (wlroots needs udev to
# discover the virtio-input keyboard/mouse — same as the X11 script).
udevd --daemon 2>/dev/null || true
udevadm trigger 2>/dev/null || true
udevadm settle --timeout=5 2>/dev/null || true
export XDG_RUNTIME_DIR=/tmp/xdg
export WLR_BACKENDS=drm
export WLR_RENDERER=pixman
export XDG_SESSION_TYPE=wayland
export LIBSEAT_BACKEND=seatd
setsid sway -c /tmp/sway.conf >/tmp/sway.log 2>&1 &
i=0
while [ $i -lt 30 ]; do
  if ls /tmp/xdg/wayland-* >/dev/null 2>&1; then break; fi
  sleep 1; i=$((i+1))
done
if ! ls /tmp/xdg/wayland-* >/dev/null 2>&1; then cat /tmp/seatd.log /tmp/sway.log >&2; exit 1; fi
echo wayland-ready")

(defn- display-info
  "The frame source for the bench: the PPM path the runner writes presented
  frames to, plus the scanout size. The path lives on the VM record's :display
  (start! resolves it from :display opts)."
  [vm]
  (let [d (:display vm)]
    (merge {:ip (:ip vm)}
           (when d {:display-path (:path d)
                    :width (:width d)
                    :height (:height d)}))))

(defn- wait-for-ready!
  "Run a desktop start script as root and return display-info once it reports
  ready."
  [vm script marker]
  (let [r (vm/exec! vm script :cwd "/tmp" :timeout-ms 120000 :root? true)]
    (when-not (str/includes? (:stdout r) marker)
      (throw (ex-info "desktop did not come up" r)))
    (display-info vm)))

(defn start-x11!
  "Start the X11 desktop (Xorg + modesetting on /dev/dri/card0 + openbox +
  xterm) in a running VM booted with :display. Returns {:ip :display-path
  :width :height}; the bench reads the PPM at :display-path."
  [vm]
  (wait-for-ready! vm x11-script "x11-ready"))

(defn start-wayland!
  "Start the Wayland desktop (sway + wlroots DRM backend on /dev/dri/card0 +
  foot) in a running VM booted with :display. Returns {:ip :display-path
  :width :height}; the bench reads the PPM at :display-path."
  [vm]
  (wait-for-ready! vm wayland-script "wayland-ready"))

(def ^:private xfce-script
  "mkdir -p /tmp/.X11-unix
chmod 1777 /tmp/.X11-unix
udevd --daemon 2>/dev/null || true
udevadm trigger 2>/dev/null || true
udevadm settle --timeout=5 2>/dev/null || true
setsid /usr/libexec/Xorg :0 -noreset -novtswitch -nolisten tcp -logfile /tmp/Xorg.0.log >/tmp/xorg.log 2>&1 &
i=0
while [ $i -lt 30 ]; do [ -S /tmp/.X11-unix/X0 ] && break; sleep 1; i=$((i+1)); done
if [ ! -S /tmp/.X11-unix/X0 ]; then cat /tmp/xorg.log >&2; exit 1; fi
setsid sh -c 'DISPLAY=:0 dbus-launch --sh-syntax startxfce4' >/tmp/xfce.log 2>&1 &
i=0
while [ $i -lt 30 ]; do pgrep -x xfce4-messenger >/dev/null 2>&1 || pgrep -f 'xfce4-panel|xfwm4' >/dev/null 2>&1; sleep 1; i=$((i+1)); done
# open a terminal so the guest is immediately usable — the user can type the
# moment the desktop appears, instead of hunting for a way to launch one
setsid sh -c 'sleep 1; DISPLAY=:0 xfce4-terminal --geometry 90x28+200+120' >/tmp/term.log 2>&1 &
# the guest is only *usable* once there is a focused window to type into, so do
# not declare ready until the terminal process actually exists (declaring ready
# early left the e2e typing into a guest with no window focused).
i=0
while [ $i -lt 25 ] && ! pgrep -x xfce4-terminal >/dev/null 2>&1; do sleep 1; i=$((i+1)); done
sleep 1
echo xfce-ready")

(defn start-xfce!
  "Start the XFCE4 desktop (Xorg modesetting on /dev/dri/card0 + startxfce4,
  both as root) in a running VM booted with :display/:keyboard/:mouse. Returns
  display-info; the bench reads the PPM at :display-path and virtio-input drives
  it like the x11/wayland desktops." [vm]
  (wait-for-ready! vm xfce-script "xfce-ready"))

(defn stop-desktop!
  "Stop desktop processes in a running VM (the VM stays booted)."
  [vm]
  (vm/exec vm "pkill -f 'Xorg|Xvfb|x11vnc|sway|wayvnc' || true" :root? true))
