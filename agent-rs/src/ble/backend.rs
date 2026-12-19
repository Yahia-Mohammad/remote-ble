use crate::protocol::{
    errors::AgentError,
    events::AgentEvent,
    op::{CharRef, DescRef, DeviceHandle, ScanFilter},
    results::ResultPayload,
};
use async_trait::async_trait;
use tokio::sync::mpsc;

/// Identifies a client-owned streaming resource inside the agent. Protocol stream IDs are only
/// unique within one WebSocket connection, so the backend must never use them as global keys.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct StreamKey {
    pub connection: u64,
    pub local_id: i64,
}

/// Reserved backend subscription used by the agent-lifetime scan coordinator.  Backends must send
/// raw advertisements to this stream: identity merging and logical filtering happen in the
/// coordinator, where replay and memory bounds are enforced.
pub const COORDINATOR_SCAN_STREAM: StreamKey = StreamKey {
    connection: 0,
    local_id: i64::MIN,
};

#[async_trait]
pub trait BleBackend: Send + Sync {
    fn capabilities(&self) -> Vec<String>;
    async fn start_scan(
        &self,
        stream: StreamKey,
        filters: Vec<ScanFilter>,
        event_tx: mpsc::Sender<AgentEvent>,
    ) -> Result<(), AgentError>;
    async fn stop_scan(&self, stream: StreamKey) -> Result<(), AgentError>;
    /// Releases every scan/observation owned by a retired WebSocket connection.
    async fn stop_connection_streams(&self, connection: u64) -> Result<(), AgentError>;
    async fn connect(
        &self,
        device: &DeviceHandle,
        event_tx: mpsc::Sender<AgentEvent>,
    ) -> Result<(), AgentError>;
    /// Hands `device`'s link to a resuming session's event channel. A warm-lease resume skips
    /// [BleBackend::connect], so without this the backend would go on treating the retired
    /// session as the holder: its unsolicited-drop report would go nowhere, and a backend that
    /// delivers notifications only to the holder would deliver none. A no-op if the link is down.
    fn rebind(&self, device: &DeviceHandle, event_tx: mpsc::Sender<AgentEvent>);
    async fn disconnect(&self, device: &DeviceHandle) -> Result<(), AgentError>;
    async fn discover(&self, device: &DeviceHandle) -> Result<ResultPayload, AgentError>;
    async fn read(
        &self,
        device: &DeviceHandle,
        char_ref: &CharRef,
    ) -> Result<ResultPayload, AgentError>;
    async fn write(
        &self,
        device: &DeviceHandle,
        char_ref: &CharRef,
        value: &[u8],
        with_response: bool,
    ) -> Result<(), AgentError>;
    async fn request_mtu(
        &self,
        device: &DeviceHandle,
        mtu: i32,
    ) -> Result<ResultPayload, AgentError>;
    /// Reads a descriptor. Gated by capability `descriptors`, which a backend advertises only if
    /// it implements both this and [BleBackend::write_descriptor].
    async fn read_descriptor(
        &self,
        device: &DeviceHandle,
        desc_ref: &DescRef,
    ) -> Result<ResultPayload, AgentError>;
    async fn write_descriptor(
        &self,
        device: &DeviceHandle,
        desc_ref: &DescRef,
        value: &[u8],
    ) -> Result<(), AgentError>;
    async fn start_observe(
        &self,
        stream: StreamKey,
        device: &DeviceHandle,
        char_ref: &CharRef,
        event_tx: mpsc::Sender<AgentEvent>,
    ) -> Result<(), AgentError>;
    async fn stop_observe(&self, stream: StreamKey) -> Result<(), AgentError>;
}

/// What a notification pump does with a notification, given who holds the device's link.
#[derive(Debug, PartialEq, Eq)]
pub enum NotificationGate {
    /// The pump's own session holds the link.
    Deliver,
    /// The link is down and nobody holds it yet: drop this one, keep the stream.
    Hold,
    /// Another session holds the link: the stream is over.
    End,
}

/// Decides [NotificationGate] for a pump that delivers to `own`. `holder` is the event channel of
/// the session holding the link, which [BleBackend::connect] sets and [BleBackend::rebind] moves
/// to a session that resumes a warm lease.
pub fn notification_gate(
    holder: Option<&mpsc::Sender<AgentEvent>>,
    own: &mpsc::Sender<AgentEvent>,
) -> NotificationGate {
    match holder {
        Some(holder) if holder.same_channel(own) => NotificationGate::Deliver,
        Some(_) => NotificationGate::End,
        None => NotificationGate::Hold,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_pump_delivers_only_to_the_session_holding_the_link() {
        let (own, _own_rx) = mpsc::channel::<AgentEvent>(1);
        let (other, _other_rx) = mpsc::channel::<AgentEvent>(1);

        assert_eq!(
            notification_gate(Some(&own.clone()), &own),
            NotificationGate::Deliver
        );
        assert_eq!(notification_gate(Some(&other), &own), NotificationGate::End);
        assert_eq!(notification_gate(None, &own), NotificationGate::Hold);
    }
}
