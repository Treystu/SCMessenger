-- V4 — Farm dial policy.
-- Canonical property: under the farm (LAN-only) profile, the dialer may
-- select only LAN TCP and BLE targets. Every other transport — Wi-Fi Direct
-- racing, QUIC, WebSocket/WSS internet transports, relay dials — is disabled
-- by the profile and can never be selected; no dial target outside the LAN
-- set or BLE exists (the 8.8.8.8-class external target is unrepresentable
-- as a dial).
-- Four-pass plan, Pass 4 (SCMessenger LAN-only build).

namespace Proofs.V4

/-- Transports the dialer could in principle name. -/
inductive Transport where
  | lanTcp
  | ble
  | wifiDirect
  | quic
  | wss
  | wsInternet
  | relayDial
deriving DecidableEq, Repr

/-- The reach class of a transport: on-LAN, BLE, or internet. -/
inductive TargetClass where
  | lan
  | ble
  | internet
deriving DecidableEq, Repr

/-- Classification of each transport. Only LAN TCP is LAN and only BLE is
    BLE; every other transport reaches the internet. -/
def classOf : Transport → TargetClass
  | .lanTcp => .lan
  | .ble => .ble
  | .wifiDirect => .internet
  | .quic => .internet
  | .wss => .internet
  | .wsInternet => .internet
  | .relayDial => .internet

/-- Whether the farm (LAN-only) profile permits dialing this transport.
    True only for LAN TCP and BLE. -/
def farmDialable : Transport → Bool
  | .lanTcp => true
  | .ble => true
  | .wifiDirect => false
  | .quic => false
  | .wss => false
  | .wsInternet => false
  | .relayDial => false

theorem dialable_implies_lan_or_ble :
    ∀ (t : Transport), farmDialable t = true →
      classOf t = TargetClass.lan ∨ classOf t = TargetClass.ble := by
  intro t ht
  cases t <;> simp [farmDialable, classOf] at ht ⊢

theorem disabled_never_dialable :
    ∀ (t : Transport),
      t = Transport.wifiDirect ∨ t = Transport.quic ∨ t = Transport.wss ∨
        t = Transport.wsInternet ∨ t = Transport.relayDial →
      farmDialable t = false := by
  intro t ht
  rcases ht with rfl | rfl | rfl | rfl | rfl <;> rfl

theorem internet_class_never_dialable :
    ∀ (t : Transport), classOf t = TargetClass.internet → farmDialable t = false := by
  intro t ht
  cases t <;> simp [farmDialable, classOf] at ht ⊢

end Proofs.V4
