-- SCMessenger canonical property proofs — root module.
-- One module per canonical property V1–V7 (four-pass plan, Pass 4).
-- A property closes only when: lake build exit 0 on the pinned
-- toolchain; the token scan is clean (no sorry/admit/sorryAx/
-- native_decide/project axioms); the #print axioms audit shows the
-- standard set only (propext, Classical.choice, Quot.sound); the
-- frozen statement hashes match; and its named binding test is green.
import Proofs.V3CanonicalIdentity
import Proofs.V1MessageState
import Proofs.V2OutboxRetention
import Proofs.V5EncryptionUsage
import Proofs.V4DialPolicy
import Proofs.V7ListenerScope
import Proofs.V6ExportCompleteness
