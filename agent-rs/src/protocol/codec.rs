use super::frame::Frame;
use thiserror::Error;

#[derive(Error, Debug)]
pub enum CodecError {
    #[error("CBOR serialization error: {0}")]
    CborSer(String),
    #[error("CBOR deserialization error: {0}")]
    CborDe(String),
}

pub fn encode_cbor(frame: &Frame) -> Result<Vec<u8>, CodecError> {
    let mut bytes = Vec::new();
    ciborium::into_writer(frame, &mut bytes).map_err(|e| CodecError::CborSer(e.to_string()))?;
    Ok(bytes)
}

pub fn decode_cbor(bytes: &[u8]) -> Result<Frame, CodecError> {
    ciborium::from_reader(bytes).map_err(|e| CodecError::CborDe(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{
        events::{AgentEvent, BleConnState},
        frame::capabilities,
        op::{CharRef, DeviceHandle, Op},
        results::{OpResult, ResultPayload},
    };
    use std::collections::BTreeSet;

    #[test]
    fn test_client_hello_roundtrip() {
        let mut caps = BTreeSet::new();
        caps.insert(capabilities::DESCRIPTORS.to_string());
        let hello = Frame::ClientHello {
            min_version: 1,
            max_version: 1,
            capabilities: caps,
            identifier_format: None,
        };

        let encoded = encode_cbor(&hello).unwrap();
        let decoded = decode_cbor(&encoded).unwrap();
        assert_eq!(hello, decoded);
    }

    #[test]
    fn test_command_roundtrip() {
        let cmd = Frame::Command {
            cid: 42,
            op: Op::Connect {
                device: DeviceHandle {
                    value: "AA:BB:CC:DD:EE:FF".into(),
                },
            },
        };

        let encoded = encode_cbor(&cmd).unwrap();
        let decoded = decode_cbor(&encoded).unwrap();
        assert_eq!(cmd, decoded);
    }

    /// A write's `value` is read as a CBOR array whose header declares its own length. A peer
    /// that declares 2^62 elements must get a decode error, not a 2^62-byte allocation that
    /// aborts the agent before any lease or size check runs.
    #[test]
    fn test_write_value_with_huge_declared_length_is_refused() {
        let write = Frame::Command {
            cid: 7,
            op: Op::Write {
                device: DeviceHandle {
                    value: "AA:BB:CC:DD:EE:FF".into(),
                },
                char: CharRef {
                    service: "180d".into(),
                    characteristic: "2a39".into(),
                    instance: 0,
                },
                value: vec![0x7a, 0x7b],
                with_response: true,
            },
        };
        let encoded = encode_cbor(&write).unwrap();
        // The value as encoded: a 2-element array of the two bytes as integers.
        let value = [0x82, 0x18, 0x7a, 0x18, 0x7b];
        let at = encoded
            .windows(value.len())
            .position(|window| window == value)
            .expect("the encoded write carries its value array");
        let mut hostile = encoded[..at].to_vec();
        hostile.push(0x9b); // array, 8-byte length follows
        hostile.extend_from_slice(&(1u64 << 62).to_be_bytes());
        hostile.extend_from_slice(&encoded[at + value.len()..]);

        assert!(decode_cbor(&hostile).is_err());
    }

    #[test]
    fn test_reply_bytes_roundtrip() {
        let reply = Frame::Reply {
            cid: 42,
            result: OpResult::Ok {
                payload: Some(ResultPayload::Bytes {
                    value: vec![0x01, 0x02, 0x03],
                }),
            },
        };

        let encoded = encode_cbor(&reply).unwrap();
        let decoded = decode_cbor(&encoded).unwrap();
        assert_eq!(reply, decoded);
    }

    #[test]
    fn test_event_conn_state_roundtrip() {
        let event = Frame::Event {
            event: AgentEvent::ConnectionState {
                device: DeviceHandle {
                    value: "1234-5678".into(),
                },
                state: BleConnState::Connected,
                reason: None,
            },
        };

        let encoded = encode_cbor(&event).unwrap();
        let decoded = decode_cbor(&encoded).unwrap();
        assert_eq!(event, decoded);
    }
}
