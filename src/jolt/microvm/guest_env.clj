;; jolt.microvm.guest-env — the pure guest login-profile export. The devShell
;; env baked into /etc/profile.d for login shells: PATH only, never
;; LD_LIBRARY_PATH (a host concern — see spec/guest_env.feature).
(ns jolt.microvm.guest-env)

(defn guest-login-env
  "The /etc/profile.d export for a resolved devShell: PATH only. LD_LIBRARY_PATH
  is deliberately omitted — nix binaries are patchelf'd with rpaths under
  /nix/store (self-contained, no guest glibc needed), and a global
  LD_LIBRARY_PATH would point musl guest binaries (curl/git/ssh) at nix glibc
  libs whose fortify symbols musl lacks (__snprintf_chk etc.)."
  [path]
  (str "export PATH=" path "${PATH:+:$PATH}\n"))
