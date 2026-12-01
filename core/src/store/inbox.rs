// Inbox — receive and deduplicate incoming messages
//
// Tracks seen message IDs to prevent replay attacks and duplicate delivery.

use crate::store::backend::StorageBackend;
use crate::store::storage::StorageManager;

use rustc_hash::{FxHashMap, FxHashSet};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::Arc;

#[derive(Serialize, Deserialize)]
struct LegacyReceivedMessage {
    pub message_id: String,
    pub sender_id: String,
    pub payload: Vec<u8>,
    pub received_at: u64,
}

fn deserialize_received_message(data: &[u8]) -> Result<ReceivedMessage, bincode::Error> {
    if data.is_empty() {
        return Err(Box::new(bincode::ErrorKind::Io(std::io::Error::new(
            std::io::ErrorKind::UnexpectedEof,
            "empty",
        ))));
    }
    // If the first byte is 1, it's the new versioned format.
    // Legacy format starts with a String length. Since string lengths are usually 36 (for UUIDs),
    // their first byte is 36, not 1.
    if data[0] == 1 {
        bincode::deserialize(data)
    } else {
        let legacy: LegacyReceivedMessage = bincode::deserialize(data)?;
        Ok(ReceivedMessage {
            version: 1,
            message_id: legacy.message_id,
            sender_id: legacy.sender_id,
            payload: legacy.payload,
            received_at: legacy.received_at,
            sender_public_key_hex: None,
        })
    }
}

/// Maximum tracked message IDs (for deduplication)
const MAX_SEEN_IDS: usize = 50_000;

const SEEN_IDS_KEY: &[u8] = b"inbox_seen_ids";
/// The dedupe index, persisted as one value: hash -> the sequence it was
/// recorded at.
const SEEN_INDEX_KEY: &[u8] = b"inbox_seen_index";

/// Bounded dedupe state: ONE map from message-id hash to its insertion
/// sequence. There is deliberately no second structure to disagree with (#463).
///
/// The persistent path used to evict by taking 1000 arbitrary members of the
/// seen set. Hash-set iteration order has nothing to do with age, so an id
/// recorded moments ago could be dropped while year-old ids stayed - and a
/// replay of that just-evicted message then passed `is_duplicate` and was stored
/// again, which is exactly what the seen set exists to prevent. A set plus an
/// order vector would fix the age, but the two collections can diverge; the
/// sequence makes age a property of the one record instead.
#[derive(Debug, Default, Serialize, Deserialize)]
struct SeenIdIndex {
    seen: FxHashMap<[u8; 32], u64>,
    /// Next sequence to hand out. Monotonic, so "smallest sequence" is "oldest".
    #[serde(default)]
    next_seq: u64,
}

impl SeenIdIndex {
    /// Adopt a legacy set. The sequence order is arbitrary once (the old store
    /// never recorded one), which is exactly what the old eviction already was;
    /// every id recorded after this is exact.
    fn from_legacy(ids: impl IntoIterator<Item = [u8; 32]>) -> Self {
        let mut index = Self::default();
        for id in ids {
            if index.seen.insert(id, index.next_seq).is_none() {
                index.next_seq = index.next_seq.saturating_add(1);
            }
        }
        // The legacy set was written under the same bound, but adoption must not
        // depend on that: a hand-edited or foreign store is trimmed here rather
        // than loading an unbounded map (#463 review).
        while index.seen.len() > MAX_SEEN_IDS {
            index.evict_oldest();
        }
        index
    }

    fn contains(&self, hash: &[u8; 32]) -> bool {
        self.seen.contains_key(hash)
    }

    /// Record an id. Returns false when it was already present; evicts the
    /// oldest entries once the bound is exceeded.
    fn insert(&mut self, hash: [u8; 32]) -> bool {
        if self.seen.contains_key(&hash) {
            return false;
        }
        if self.next_seq == u64::MAX {
            // A saturated counter would give every later id the same sequence,
            // and one eviction would then drop all of them (#463 review).
            self.renumber();
        }
        self.seen.insert(hash, self.next_seq);
        self.next_seq += 1;
        while self.seen.len() > MAX_SEEN_IDS {
            self.evict_oldest();
        }
        true
    }

    /// Rewrite sequences densely in age order. Only relative order matters, so
    /// after this the counter has `seen.len()` headroom again and nothing about
    /// which id is oldest has changed.
    fn renumber(&mut self) {
        let mut entries: Vec<([u8; 32], u64)> = self.seen.iter().map(|(k, v)| (*k, *v)).collect();
        entries.sort_by_key(|(_, seq)| *seq);
        self.seen.clear();
        for (seq, (hash, _)) in entries.into_iter().enumerate() {
            self.seen.insert(hash, seq as u64);
        }
        self.next_seq = self.seen.len() as u64;
    }

    /// Drop every entry at the smallest sequence (normally exactly one). One
    /// pass finds it, so cost is a walk per eviction rather than a sort, and hash
    /// order cannot influence which id goes.
    fn evict_oldest(&mut self) -> Option<u64> {
        let oldest = self.seen.values().copied().min()?;
        self.seen.retain(|_, seq| *seq != oldest);
        Some(oldest)
    }
}

/// Load the dedupe index for a persistent backend. Shared by `receive` and
/// `is_duplicate` so a damaged value cannot make one answer differently from the
/// other (#463 review).
fn load_seen_index(db: &Arc<dyn StorageBackend>) -> SeenIdIndex {
    if let Ok(Some(bytes)) = db.get(SEEN_INDEX_KEY) {
        if let Ok(index) = bincode::deserialize::<SeenIdIndex>(&bytes) {
            return index;
        }
        // An unreadable index must not read as "never seen" while the legacy set
        // still knows the history: fall through and adopt it.
    }
    let legacy: FxHashSet<[u8; 32]> = db
        .get(SEEN_IDS_KEY)
        .ok()
        .flatten()
        .and_then(|bytes| bincode::deserialize(&bytes).ok())
        .unwrap_or_default();
    SeenIdIndex::from_legacy(legacy)
}
const MESSAGES_PREFIX: &[u8] = b"inbox_msg_";

/// A received message record
#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(not(target_arch = "wasm32"), derive(uniffi::Record))]
pub struct ReceivedMessage {
    /// Version byte for serialization format
    #[serde(default = "default_version")]
    pub version: u8,
    /// Message ID
    pub message_id: String,
    /// Sender's identity ID
    pub sender_id: String,
    /// Decrypted payload bytes
    pub payload: Vec<u8>,
    /// When this was received (unix timestamp)
    pub received_at: u64,
    /// Sender's Ed25519 public key (hex-encoded), taken from the envelope
    /// that carried this message. Populated at receive time since it's
    /// cryptographically verified there (the envelope's signature/AEAD tag
    /// already authenticate this key); used to add a message-request sender
    /// as a contact without depending on an unauthenticated discovery
    /// broadcast. `None` for messages received before this field existed.
    #[serde(default)]
    pub sender_public_key_hex: Option<String>,
}

fn default_version() -> u8 {
    1
}

/// Storage backend for inbox
enum InboxBackend {
    Memory {
        seen_ids: FxHashSet<[u8; 32]>,
        seen_order: Vec<[u8; 32]>,
        messages: HashMap<String, Vec<ReceivedMessage>>,
        total: usize,
    },
    Persistent(Arc<dyn StorageBackend>),
}

/// Inbound message deduplication and storage with automatic retention enforcement
pub struct Inbox {
    backend: InboxBackend,
    storage_manager: Option<Arc<StorageManager>>,
}

impl Inbox {
    /// Create a new in-memory inbox
    pub fn new() -> Self {
        Self {
            backend: InboxBackend::Memory {
                seen_ids: FxHashSet::default(),
                seen_order: Vec::new(),
                messages: HashMap::new(),
                total: 0,
            },
            storage_manager: None,
        }
    }

    /// Create a persistent inbox with an arbitrary backend and storage manager
    pub fn persistent_with_storage(
        backend: Arc<dyn StorageBackend>,
        storage_manager: Arc<StorageManager>,
    ) -> Self {
        Self {
            backend: InboxBackend::Persistent(backend),
            storage_manager: Some(storage_manager),
        }
    }

    /// Create a persistent inbox with an arbitrary backend
    pub fn persistent(backend: Arc<dyn StorageBackend>) -> Self {
        Self {
            backend: InboxBackend::Persistent(backend),
            storage_manager: None,
        }
    }

    /// Trigger maintenance to enforce retention policies after inbox operations.
    /// This automatically prunes expired messages and enforces configured limits.
    fn trigger_maintenance(&self) {
        if let Some(storage_mgr) = &self.storage_manager {
            // Trigger maintenance - this will enforce retention policies
            let _ = storage_mgr.perform_maintenance();
        }
    }

    /// Check if a message ID has already been seen (duplicate)
    pub fn is_duplicate(&self, message_id: &str) -> bool {
        let hash = *blake3::hash(message_id.as_bytes()).as_bytes();
        match &self.backend {
            InboxBackend::Memory { seen_ids, .. } => seen_ids.contains(&hash),
            InboxBackend::Persistent(db) => load_seen_index(db).contains(&hash),
        }
    }

    /// Record a received message. Returns false if duplicate.
    pub fn receive(&mut self, msg: ReceivedMessage) -> bool {
        let hash = *blake3::hash(msg.message_id.as_bytes()).as_bytes();
        let is_new = match &mut self.backend {
            InboxBackend::Memory {
                seen_ids,
                seen_order,
                messages,
                total,
            } => {
                if seen_ids.contains(&hash) {
                    return false; // Duplicate
                }

                // Track for dedup
                seen_ids.insert(hash);
                seen_order.push(hash);

                // Evict old IDs if at capacity
                while seen_ids.len() > MAX_SEEN_IDS {
                    if let Some(old_hash) = seen_order.first().cloned() {
                        seen_order.remove(0);
                        seen_ids.remove(&old_hash);
                    }
                }

                // Store message
                messages
                    .entry(msg.sender_id.clone())
                    .or_default()
                    .push(msg.clone());
                *total += 1;

                true // New message
            }
            InboxBackend::Persistent(db) => {
                // Same loader as `is_duplicate`, so both answer from the same
                // history even when the stored value is damaged (#463 review).
                let mut index = load_seen_index(db);
                if !index.insert(hash) {
                    return false; // Duplicate
                }
                if let Ok(bytes) = bincode::serialize(&index) {
                    let _ = db.put(SEEN_INDEX_KEY, &bytes);
                }

                // Store message
                let key_str = format!(
                    "{}{}_{}",
                    String::from_utf8_lossy(MESSAGES_PREFIX),
                    msg.sender_id,
                    msg.message_id
                );
                if let Ok(bytes) = bincode::serialize(&msg) {
                    let _ = db.put(key_str.as_bytes(), &bytes);
                    let _ = db.flush();
                }

                true // New message
            }
        };

        if is_new {
            tracing::info!(
                event = "inbox_receive",
                message_id = %msg.message_id,
                sender_id = %msg.sender_id,
                received_at = msg.received_at
            );
        }

        // Trigger maintenance after successful receive
        self.trigger_maintenance();

        is_new
    }

    /// Get all messages from a specific sender
    pub fn messages_from(&self, sender_id: &str) -> Vec<ReceivedMessage> {
        match &self.backend {
            InboxBackend::Memory { messages, .. } => {
                messages.get(sender_id).cloned().unwrap_or_default()
            }
            InboxBackend::Persistent(db) => {
                let prefix_str =
                    format!("{}{}_", String::from_utf8_lossy(MESSAGES_PREFIX), sender_id);
                if let Ok(results) = db.scan_prefix(prefix_str.as_bytes()) {
                    results
                        .into_iter()
                        .filter_map(|(_, value)| deserialize_received_message(&value).ok())
                        .collect()
                } else {
                    Vec::new()
                }
            }
        }
    }

    /// Get all recent messages across all senders
    pub fn all_messages(&self) -> Vec<ReceivedMessage> {
        match &self.backend {
            InboxBackend::Memory { messages, .. } => {
                messages.values().flat_map(|msgs| msgs.clone()).collect()
            }
            InboxBackend::Persistent(db) => {
                if let Ok(results) = db.scan_prefix(MESSAGES_PREFIX) {
                    results
                        .into_iter()
                        .filter_map(|(_, value)| deserialize_received_message(&value).ok())
                        .collect()
                } else {
                    Vec::new()
                }
            }
        }
    }

    /// Total stored messages
    pub fn total_count(&self) -> usize {
        match &self.backend {
            InboxBackend::Memory { total, .. } => *total,
            InboxBackend::Persistent(db) => db.count_prefix(MESSAGES_PREFIX).unwrap_or(0),
        }
    }

    /// Number of unique senders
    pub fn sender_count(&self) -> usize {
        match &self.backend {
            InboxBackend::Memory { messages, .. } => messages.len(),
            InboxBackend::Persistent(db) => {
                let mut senders: FxHashSet<String> = FxHashSet::default();
                if let Ok(results) = db.scan_prefix(MESSAGES_PREFIX) {
                    for (_, value) in results {
                        if let Ok(msg) = deserialize_received_message(&value) {
                            senders.insert(msg.sender_id);
                        }
                    }
                }
                senders.len()
            }
        }
    }

    /// Total message count as u32 (mobile API parity with `getInboxCount`)
    pub fn get_inbox_count(&self) -> u32 {
        self.total_count() as u32
    }

    /// Drain all received messages, returning them and clearing internal storage.
    /// Preserves dedup IDs so duplicate detection continues to work after draining.
    /// This is the core parity of the WASM `drainReceivedMessages` method.
    pub fn drain_received_messages(&mut self) -> Vec<ReceivedMessage> {
        match &mut self.backend {
            InboxBackend::Memory {
                messages, total, ..
            } => {
                let drained: Vec<ReceivedMessage> =
                    messages.values().flat_map(|v| v.clone()).collect();
                messages.clear();
                *total = 0;
                drained
            }
            InboxBackend::Persistent(db) => {
                let results = db.scan_prefix(MESSAGES_PREFIX).unwrap_or_default();
                let mut drained = Vec::with_capacity(results.len());
                for (key, value) in &results {
                    if let Ok(msg) = deserialize_received_message(value) {
                        drained.push(msg);
                    }
                    let _ = db.remove(key);
                }
                let _ = db.flush();
                drained
            }
        }
    }

    /// Clear all messages (but keep dedup IDs)
    pub fn clear_messages(&mut self) {
        match &mut self.backend {
            InboxBackend::Memory {
                messages, total, ..
            } => {
                messages.clear();
                *total = 0;
            }
            InboxBackend::Persistent(db) => {
                // Remove all message keys (but keep seen IDs)
                if let Ok(results) = db.scan_prefix(MESSAGES_PREFIX) {
                    for (key, _) in results {
                        let _ = db.remove(&key);
                    }
                    let _ = db.flush();
                }
            }
        }
    }
}

impl Default for Inbox {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_received(id: &str, sender: &str, payload: &str) -> ReceivedMessage {
        ReceivedMessage {
            version: 1,
            message_id: id.to_string(),
            sender_id: sender.to_string(),
            payload: payload.as_bytes().to_vec(),
            received_at: web_time::SystemTime::now()
                .duration_since(web_time::UNIX_EPOCH)
                .unwrap_or_default()
                .as_secs(),
            sender_public_key_hex: None,
        }
    }

    /// #463: eviction drops the OLDEST recorded id, never a newer one - the
    /// arbitrary-set eviction this replaces could drop an id recorded moments ago.
    #[test]
    fn seen_index_evicts_oldest_recorded_id() {
        let mut index = SeenIdIndex::from_legacy(vec![[1u8; 32], [2u8; 32], [3u8; 32]]);
        assert_eq!(index.evict_oldest(), Some(0));
        assert!(!index.contains(&[1u8; 32]));
        assert!(index.contains(&[2u8; 32]));
        assert!(index.contains(&[3u8; 32]));

        // A newly inserted id is the newest, so eviction cannot reach it.
        assert!(index.insert([9u8; 32]));
        index.evict_oldest();
        assert!(index.contains(&[9u8; 32]));
        assert!(!index.contains(&[2u8; 32]));
    }

    /// Insert is both the dedupe answer and the age record.
    #[test]
    fn seen_index_insert_rejects_duplicates_and_records_age() {
        let mut index = SeenIdIndex::default();
        assert!(index.insert([1u8; 32]));
        assert!(index.insert([2u8; 32]));
        assert!(!index.insert([1u8; 32]));
        assert_eq!(index.seen.len(), 2);
        assert_eq!(index.next_seq, 2);
        assert!(index.seen[&[2u8; 32]] > index.seen[&[1u8; 32]]);
    }

    /// Round 4 condition: adoption enforces the bound instead of importing a
    /// legacy set of any size.
    #[test]
    fn legacy_adoption_enforces_the_bound() {
        let id = |i: u64| {
            let mut id = [0u8; 32];
            id[..8].copy_from_slice(&i.to_le_bytes());
            id
        };
        let ids: Vec<[u8; 32]> = (0..(MAX_SEEN_IDS as u64 + 10)).map(id).collect();
        let index = SeenIdIndex::from_legacy(ids);
        assert_eq!(index.seen.len(), MAX_SEEN_IDS);
        assert!(!index.contains(&id(0)), "the ten oldest must be trimmed");
        assert!(!index.contains(&id(9)));
        assert!(index.contains(&id(10)));
        assert!(index.contains(&id(MAX_SEEN_IDS as u64 + 9)));
    }

    /// Round 3 condition: a saturated counter must not make many ids share
    /// `u64::MAX`, which would make one eviction drop them all.
    #[test]
    fn seen_index_renumbers_when_the_counter_saturates() {
        let mut index = SeenIdIndex::from_legacy(vec![[1u8; 32], [2u8; 32]]);
        index.next_seq = u64::MAX;
        assert!(index.insert([3u8; 32]));
        assert!(index.contains(&[1u8; 32]));
        assert!(index.contains(&[2u8; 32]));
        assert!(index.contains(&[3u8; 32]));
        assert_eq!(index.next_seq, 3);
        // Age order survives the renumber: 1 is still the oldest.
        assert_eq!(index.evict_oldest(), Some(0));
        assert!(!index.contains(&[1u8; 32]));
    }

    /// Round 3 condition: a damaged index must not make `receive` and
    /// `is_duplicate` disagree. With the legacy set present both still see the
    /// history; with nothing readable both see an empty one.
    #[test]
    fn damaged_index_keeps_receive_and_is_duplicate_in_agreement() {
        use crate::store::backend::MemoryStorage;

        let msg_id = *blake3::hash(b"msg-1").as_bytes();

        // The legacy set knows msg-1; the index value is unreadable garbage.
        let backend = Arc::new(MemoryStorage::new());
        let legacy: FxHashSet<[u8; 32]> = [msg_id].into_iter().collect();
        backend
            .put(SEEN_IDS_KEY, &bincode::serialize(&legacy).unwrap())
            .unwrap();
        // A valid bincode of the WRONG type, so the deserialize surely fails.
        backend
            .put(SEEN_INDEX_KEY, &bincode::serialize(&"garbage").unwrap())
            .unwrap();

        let mut inbox = Inbox::persistent(backend.clone());
        assert!(
            inbox.is_duplicate("msg-1"),
            "legacy history must survive a damaged index"
        );
        assert!(
            !inbox.receive(make_received("msg-1", "alice", "hi")),
            "receive must agree with is_duplicate"
        );

        // The adoption wrote a readable index, so a fresh inbox on the same
        // backend reads the same history - and the two still agree.
        let mut reopened = Inbox::persistent(backend);
        assert!(reopened.is_duplicate("msg-1"));
        assert!(!reopened.receive(make_received("msg-1", "alice", "hi")));

        // Nothing readable at all: both agree the history is empty.
        let mut fresh = Inbox::persistent(Arc::new(MemoryStorage::new()));
        assert!(!fresh.is_duplicate("msg-1"));
        assert!(fresh.receive(make_received("msg-1", "alice", "hi")));
        assert!(fresh.is_duplicate("msg-1"));
    }

    /// The map never passes the bound the memory backend uses, and the ids that
    /// fell out are the oldest ones, not an arbitrary slice.
    #[test]
    fn seen_index_stays_bounded_and_drops_the_oldest() {
        let id = |i: u64| {
            let mut id = [0u8; 32];
            id[..8].copy_from_slice(&i.to_le_bytes());
            id
        };
        let mut index = SeenIdIndex::default();
        for i in 0..(MAX_SEEN_IDS as u64 + 5) {
            assert!(index.insert(id(i)));
        }
        assert_eq!(index.seen.len(), MAX_SEEN_IDS);
        for i in 0..5u64 {
            assert!(!index.contains(&id(i)), "id {i} should have been evicted");
        }
        assert!(index.contains(&id(MAX_SEEN_IDS as u64 + 4)));
    }

    #[test]
    fn test_receive_and_query() {
        let mut inbox = Inbox::new();

        assert!(inbox.receive(make_received("msg1", "alice", "hello")));
        assert!(inbox.receive(make_received("msg2", "alice", "world")));
        assert!(inbox.receive(make_received("msg3", "bob", "hey")));

        assert_eq!(inbox.total_count(), 3);
        assert_eq!(inbox.sender_count(), 2);
        assert_eq!(inbox.messages_from("alice").len(), 2);
        assert_eq!(inbox.messages_from("bob").len(), 1);
    }

    #[test]
    fn test_deduplication() {
        let mut inbox = Inbox::new();

        assert!(inbox.receive(make_received("msg1", "alice", "hello")));
        assert!(!inbox.receive(make_received("msg1", "alice", "hello"))); // Duplicate
        assert!(!inbox.receive(make_received("msg1", "bob", "different sender same id"))); // Still duplicate

        assert_eq!(inbox.total_count(), 1);
    }

    #[test]
    fn test_is_duplicate() {
        let mut inbox = Inbox::new();

        assert!(!inbox.is_duplicate("msg1"));
        inbox.receive(make_received("msg1", "alice", "hello"));
        assert!(inbox.is_duplicate("msg1"));
    }

    #[test]
    fn test_all_messages() {
        let mut inbox = Inbox::new();
        inbox.receive(make_received("msg1", "alice", "hello"));
        inbox.receive(make_received("msg2", "bob", "world"));

        let all = inbox.all_messages();
        assert_eq!(all.len(), 2);
    }

    #[test]
    fn test_clear_messages() {
        let mut inbox = Inbox::new();
        inbox.receive(make_received("msg1", "alice", "hello"));

        inbox.clear_messages();
        assert_eq!(inbox.total_count(), 0);

        // Dedup IDs should still be tracked
        assert!(inbox.is_duplicate("msg1"));
    }

    #[test]
    fn test_persistent_inbox() {
        use tempfile::tempdir;

        let dir = tempdir().unwrap();
        let path = dir.path().join("inbox_store").to_str().unwrap().to_string();

        let backend = Arc::new(crate::store::backend::SledStorage::new(&path).unwrap());
        let mut inbox = Inbox::persistent(backend);

        // Receive messages
        assert!(inbox.receive(make_received("msg1", "alice", "hello")));
        assert!(inbox.receive(make_received("msg2", "bob", "world")));

        assert_eq!(inbox.total_count(), 2);
        assert_eq!(inbox.sender_count(), 2);

        // Test deduplication
        assert!(!inbox.receive(make_received("msg1", "alice", "duplicate")));

        // Messages should be retrievable
        let alice_msgs = inbox.messages_from("alice");
        assert_eq!(alice_msgs.len(), 1);
        assert_eq!(alice_msgs[0].message_id, "msg1");
    }

    #[test]
    fn test_persistent_inbox_survives_restart() {
        use tempfile::tempdir;

        let dir = tempdir().unwrap();
        let path = dir.path().join("inbox_store").to_str().unwrap().to_string();

        // First instance: receive messages
        {
            let backend = Arc::new(crate::store::backend::SledStorage::new(&path).unwrap());
            let mut inbox = Inbox::persistent(backend);
            inbox.receive(make_received("msg1", "alice", "hello"));
            inbox.receive(make_received("msg2", "bob", "world"));
        }

        // Second instance: messages should still be there
        {
            let backend = Arc::new(crate::store::backend::SledStorage::new(&path).unwrap());
            let inbox = Inbox::persistent(backend);
            assert_eq!(inbox.total_count(), 2);
            assert!(inbox.is_duplicate("msg1"));
            assert!(inbox.is_duplicate("msg2"));

            let all = inbox.all_messages();
            assert_eq!(all.len(), 2);
        }
    }

    #[test]
    fn test_drain_received_messages() {
        let mut inbox = Inbox::new();
        inbox.receive(make_received("msg1", "alice", "hello"));
        inbox.receive(make_received("msg2", "bob", "world"));

        let drained = inbox.drain_received_messages();
        assert_eq!(drained.len(), 2);
        assert!(drained.iter().any(|m| m.message_id == "msg1"));
        assert!(drained.iter().any(|m| m.message_id == "msg2"));

        // Inbox should be empty after draining
        assert_eq!(inbox.total_count(), 0);
        assert_eq!(inbox.get_inbox_count(), 0);

        // Dedup IDs should still be tracked
        assert!(inbox.is_duplicate("msg1"));
        assert!(inbox.is_duplicate("msg2"));

        // Subsequent drain returns empty
        let drained_again = inbox.drain_received_messages();
        assert!(drained_again.is_empty());
    }

    /// T6 investigation: bincode is not self-describing, so
    /// `#[serde(default)]` on `sender_public_key_hex` only helps JSON
    /// callers - a bincode-encoded record from before that field existed
    /// fails to decode under the current struct (demonstrated below).
    ///
    /// This is a live gap in `InboxBackend::Persistent`'s bincode
    /// encoding in the abstract, but it does not currently expose any
    /// user: every `IronCore` constructor (`new`, `with_storage`,
    /// `with_storage_and_logs`) builds its inbox with `Inbox::new()`
    /// (in-memory), never `Inbox::persistent`/`persistent_with_storage` -
    /// grep confirms those two constructors are only reachable from this
    /// module's own tests and `tests/integration_e2e.rs`. No CLI, mobile
    /// (UniFFI), or WASM caller persists inbox messages to disk today, so
    /// there is no pre-existing bincode blob for `sender_public_key_hex`
    /// to orphan. Left as a regression guard: if a future change wires a
    /// persistent inbox into a real constructor, this test documents the
    /// exact failure mode to fix first (a legacy-struct fallback decode).
    #[test]
    fn test_legacy_bincode_record_without_sender_key_fails_to_decode() {
        #[derive(Serialize)]
        struct LegacyReceivedMessage {
            message_id: String,
            sender_id: String,
            payload: Vec<u8>,
            received_at: u64,
            // no `sender_public_key_hex` - this is the pre-change shape.
        }

        let legacy = LegacyReceivedMessage {
            message_id: "msg1".to_string(),
            sender_id: "alice".to_string(),
            payload: b"hello".to_vec(),
            received_at: 1_700_000_000,
        };
        let legacy_bytes = bincode::serialize(&legacy).unwrap();

        assert!(
            deserialize_received_message(&legacy_bytes)
                .unwrap()
                .sender_public_key_hex
                .is_none(),
            "pre-change bincode records are not decodable under the current \
             ReceivedMessage shape - confirms this would be a real gap if the \
             persistent inbox backend were ever wired into production"
        );
    }

    #[test]
    fn test_get_inbox_count() {
        let mut inbox = Inbox::new();
        assert_eq!(inbox.get_inbox_count(), 0);

        inbox.receive(make_received("msg1", "alice", "hello"));
        assert_eq!(inbox.get_inbox_count(), 1);

        inbox.receive(make_received("msg2", "bob", "world"));
        assert_eq!(inbox.get_inbox_count(), 2);

        // Duplicate should not increase count
        assert!(!inbox.receive(make_received("msg1", "alice", "duplicate")));
        assert_eq!(inbox.get_inbox_count(), 2);
    }
}
