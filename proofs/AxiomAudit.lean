-- Axiom audit for the SCMessenger canonical property proofs (Pass 4).
-- Run by lean_ci.sh stage 4: every registered theorem's axiom set must
-- be a subset of the standard set (propext, Classical.choice,
-- Quot.sound) or empty. This file is NOT part of the lake library; it
-- is elaborated directly with `lean -R . AxiomAudit.lean`.
import Proofs

#print axioms Proofs.V3.resolve_deterministic
#print axioms Proofs.V3.resolved_id_backed_by_book
#print axioms Proofs.V3.discovered_implies_direct
#print axioms Proofs.V3.gossip_only_contributes_nothing
#print axioms Proofs.V3.discovered_count_eq

#print axioms Proofs.V1.delivered_terminal
#print axioms Proofs.V1.delivered_requires_receipt
#print axioms Proofs.V1.verdict_then_receipt_delivers
#print axioms Proofs.V1.ack_is_not_delivery

#print axioms Proofs.V2.restart_retains
#print axioms Proofs.V2.pending_count_eq
#print axioms Proofs.V2.retained_until_terminal

#print axioms Proofs.V5.prepare_uses_resolved_key
#print axioms Proofs.V5.prepare_sealed
#print axioms Proofs.V5.prepare_unresolved_none
#print axioms Proofs.V5.raw_hash_never_addressed

#print axioms Proofs.V4.dialable_implies_lan_or_ble
#print axioms Proofs.V4.disabled_never_dialable
#print axioms Proofs.V4.internet_class_never_dialable

#print axioms Proofs.V7.no_public_listener
#print axioms Proofs.V7.all_public_no_binds
#print axioms Proofs.V7.lan_listeners_kept

#print axioms Proofs.V6.section_is_whole_store
#print axioms Proofs.V6.header_count_agrees
#print axioms Proofs.V6.stamp_carried
#print axioms Proofs.V6.share_exactly_one
