use super::TransportKind;
use crate::detection::classifier::DeviceType;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ConnectionInfo {
    pub device: DeviceType,
    pub transport: TransportKind,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionState {
    Disconnected,
    DeviceDetected(ConnectionInfo),
    Connecting(ConnectionInfo),
    Connected(ConnectionInfo),
    Failed {
        connection: ConnectionInfo,
        reason: String,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionEvent {
    DeviceDetected(ConnectionInfo),
    DeviceRemoved(ConnectionInfo),
    StartConnection,
    ConnectionSucceeded,
    ConnectionFailed(String),
    ConnectionTimedOut,
    RetryConnection,
    Disconnect,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TransitionError {
    InvalidTransition {
        from: SessionState,
        event: &'static str,
    },
    SessionBusy {
        active: ConnectionInfo,
        requested: ConnectionInfo,
    },
}

pub fn transition(
    current: &SessionState,
    event: SessionEvent,
) -> Result<SessionState, TransitionError> {
    let event_name = match &event {
        SessionEvent::DeviceDetected(_) => "DeviceDetected",
        SessionEvent::DeviceRemoved(_) => "DeviceRemoved",
        SessionEvent::StartConnection => "StartConnection",
        SessionEvent::ConnectionSucceeded => "ConnectionSucceeded",
        SessionEvent::ConnectionFailed(_) => "ConnectionFailed",
        SessionEvent::ConnectionTimedOut => "ConnectionTimedOut",
        SessionEvent::RetryConnection => "RetryConnection",
        SessionEvent::Disconnect => "Disconnect",
    };

    match (current, event) {
        (SessionState::Disconnected, SessionEvent::DeviceDetected(info))
            if info.device != DeviceType::Unknown =>
        {
            Ok(SessionState::DeviceDetected(info))
        }

        (SessionState::DeviceDetected(info), SessionEvent::StartConnection)
            if info.device != DeviceType::Unknown =>
        {
            Ok(SessionState::Connecting(*info))
        }

        (SessionState::Connecting(info), SessionEvent::ConnectionSucceeded) => {
            Ok(SessionState::Connected(*info))
        }

        (SessionState::Connecting(info), SessionEvent::ConnectionFailed(reason)) => {
            Ok(SessionState::Failed {
                connection: *info,
                reason,
            })
        }

        (SessionState::Connecting(info), SessionEvent::ConnectionTimedOut) => {
            Ok(SessionState::Failed {
                connection: *info,
                reason: "Connection timed out".to_string(),
            })
        }

        (SessionState::Failed { connection, .. }, SessionEvent::RetryConnection) => {
            Ok(SessionState::Connecting(*connection))
        }

        // A second device cannot take over an occupied session.
        (
            SessionState::DeviceDetected(active)
            | SessionState::Connecting(active)
            | SessionState::Connected(active),
            SessionEvent::DeviceDetected(requested),
        ) => Err(TransitionError::SessionBusy {
            active: *active,
            requested,
        }),

        // Only removal of the active device may end its session.
        (
            SessionState::DeviceDetected(active)
            | SessionState::Connecting(active)
            | SessionState::Connected(active),
            SessionEvent::DeviceRemoved(removed),
        ) if *active == removed => Ok(SessionState::Disconnected),

        // Explicit application-level disconnect.
        (_, SessionEvent::Disconnect) => Ok(SessionState::Disconnected),

        _ => Err(TransitionError::InvalidTransition {
            from: current.clone(),
            event: event_name,
        }),
    }
}

pub struct SessionManager {
    state: SessionState,
}

impl SessionManager {
    pub fn new() -> Self {
        Self {
            state: SessionState::Disconnected,
        }
    }

    pub fn state(&self) -> &SessionState {
        &self.state
    }

    pub fn state_code(&self) -> i32 {
        match &self.state {
            SessionState::Disconnected => 0,
            SessionState::DeviceDetected(_) => 1,
            SessionState::Connecting(_) => 2,
            SessionState::Connected(_) => 3,
            SessionState::Failed { .. } => 4,
        }
    }

    pub fn active_connection(&self) -> Option<ConnectionInfo> {
        match &self.state {
            SessionState::Disconnected => None,
            SessionState::DeviceDetected(info)
            | SessionState::Connecting(info)
            | SessionState::Connected(info) => Some(*info),
            SessionState::Failed { connection, .. } => Some(*connection),
        }
    }

    pub fn last_failure_reason(&self) -> Option<&str> {
        match &self.state {
            SessionState::Failed { reason, .. } => Some(reason.as_str()),
            _ => None,
        }
    }

    pub fn handle_event(&mut self, event: SessionEvent) -> Result<(), TransitionError> {
        let next_state = transition(&self.state, event)?;
        self.state = next_state;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_connection(device: DeviceType) -> ConnectionInfo {
        ConnectionInfo {
            device,
            transport: TransportKind::Usb,
        }
    }

    #[test]
    fn detects_device() {
        let info = test_connection(DeviceType::IOS);

        assert_eq!(
            transition(
                &SessionState::Disconnected,
                SessionEvent::DeviceDetected(info),
            ),
            Ok(SessionState::DeviceDetected(info))
        );
    }

    #[test]
    fn starts_connection() {
        let info = test_connection(DeviceType::Android);

        assert_eq!(
            transition(
                &SessionState::DeviceDetected(info),
                SessionEvent::StartConnection,
            ),
            Ok(SessionState::Connecting(info))
        );
    }

    #[test]
    fn completes_connection() {
        let info = test_connection(DeviceType::IOS);

        assert_eq!(
            transition(
                &SessionState::Connecting(info),
                SessionEvent::ConnectionSucceeded,
            ),
            Ok(SessionState::Connected(info))
        );
    }

    #[test]
    fn handles_connection_failure() {
        let info = test_connection(DeviceType::Android);

        assert_eq!(
            transition(
                &SessionState::Connecting(info),
                SessionEvent::ConnectionFailed("USB handshake failed".to_string()),
            ),
            Ok(SessionState::Failed {
                connection: info,
                reason: "USB handshake failed".to_string(),
            })
        );
    }

    #[test]
    fn disconnects_session() {
        let info = test_connection(DeviceType::IOS);

        assert_eq!(
            transition(&SessionState::Connected(info), SessionEvent::Disconnect,),
            Ok(SessionState::Disconnected)
        );
    }

    #[test]
    fn rejects_unknown_device_connection() {
        let info = test_connection(DeviceType::Unknown);

        assert!(
            transition(
                &SessionState::DeviceDetected(info),
                SessionEvent::StartConnection,
            )
            .is_err()
        );
    }

    #[test]
    fn rejects_invalid_transition() {
        assert!(
            transition(
                &SessionState::Disconnected,
                SessionEvent::ConnectionSucceeded,
            )
            .is_err()
        );
    }

    #[test]
    fn manager_starts_disconnected() {
        let manager = SessionManager::new();

        assert_eq!(*manager.state(), SessionState::Disconnected);
    }

    #[test]
    fn manager_updates_session_state() {
        let mut manager = SessionManager::new();
        let info = test_connection(DeviceType::IOS);

        manager
            .handle_event(SessionEvent::DeviceDetected(info))
            .unwrap();

        manager.handle_event(SessionEvent::StartConnection).unwrap();

        assert_eq!(*manager.state(), SessionState::Connecting(info));
    }

    #[test]
    fn manager_preserves_state_after_invalid_event() {
        let mut manager = SessionManager::new();

        let result = manager.handle_event(SessionEvent::ConnectionSucceeded);

        assert!(result.is_err());

        assert_eq!(*manager.state(), SessionState::Disconnected);
    }

    #[test]
    fn manager_handles_disconnect() {
        let mut manager = SessionManager::new();
        let info = test_connection(DeviceType::Android);

        manager
            .handle_event(SessionEvent::DeviceDetected(info))
            .unwrap();

        manager.handle_event(SessionEvent::StartConnection).unwrap();

        manager.handle_event(SessionEvent::Disconnect).unwrap();

        assert_eq!(*manager.state(), SessionState::Disconnected);
    }

    #[test]
    fn rejects_second_device_while_connected() {
        let active = test_connection(DeviceType::IOS);
        let requested = test_connection(DeviceType::Android);
        let current = SessionState::Connected(active);

        let result = transition(&current, SessionEvent::DeviceDetected(requested));

        assert_eq!(
            result,
            Err(TransitionError::SessionBusy { active, requested })
        );
    }

    #[test]
    fn rejects_second_device_while_connecting() {
        let active = test_connection(DeviceType::Android);
        let requested = test_connection(DeviceType::IOS);
        let current = SessionState::Connecting(active);

        let result = transition(&current, SessionEvent::DeviceDetected(requested));

        assert!(matches!(result, Err(TransitionError::SessionBusy { .. })));
    }

    #[test]
    fn manager_preserves_active_session_when_second_device_arrives() {
        let mut manager = SessionManager::new();
        let first = test_connection(DeviceType::IOS);
        let second = test_connection(DeviceType::Android);

        manager
            .handle_event(SessionEvent::DeviceDetected(first))
            .unwrap();

        manager.handle_event(SessionEvent::StartConnection).unwrap();

        manager
            .handle_event(SessionEvent::ConnectionSucceeded)
            .unwrap();

        let result = manager.handle_event(SessionEvent::DeviceDetected(second));

        assert!(matches!(result, Err(TransitionError::SessionBusy { .. })));

        assert_eq!(*manager.state(), SessionState::Connected(first));
    }

    #[test]
    fn removes_device_while_detected() {
        let info = test_connection(DeviceType::IOS);

        assert_eq!(
            transition(
                &SessionState::DeviceDetected(info),
                SessionEvent::DeviceRemoved(info),
            ),
            Ok(SessionState::Disconnected)
        );
    }

    #[test]
    fn removes_device_while_connecting() {
        let info = test_connection(DeviceType::Android);

        assert_eq!(
            transition(
                &SessionState::Connecting(info),
                SessionEvent::DeviceRemoved(info),
            ),
            Ok(SessionState::Disconnected)
        );
    }

    #[test]
    fn removes_device_while_connected() {
        let info = test_connection(DeviceType::IOS);

        assert_eq!(
            transition(
                &SessionState::Connected(info),
                SessionEvent::DeviceRemoved(info),
            ),
            Ok(SessionState::Disconnected)
        );
    }

    #[test]
    fn stale_removal_does_not_disconnect_active_device() {
        let active = test_connection(DeviceType::IOS);
        let removed = test_connection(DeviceType::Android);
        let current = SessionState::Connected(active);

        assert!(transition(&current, SessionEvent::DeviceRemoved(removed),).is_err());

        assert_eq!(current, SessionState::Connected(active));
    }

    #[test]
    fn new_device_can_connect_after_removal() {
        let mut manager = SessionManager::new();
        let first = test_connection(DeviceType::IOS);
        let second = test_connection(DeviceType::Android);

        manager
            .handle_event(SessionEvent::DeviceDetected(first))
            .unwrap();

        manager.handle_event(SessionEvent::StartConnection).unwrap();

        manager
            .handle_event(SessionEvent::ConnectionSucceeded)
            .unwrap();

        manager
            .handle_event(SessionEvent::DeviceRemoved(first))
            .unwrap();

        assert_eq!(*manager.state(), SessionState::Disconnected);

        manager
            .handle_event(SessionEvent::DeviceDetected(second))
            .unwrap();

        assert_eq!(*manager.state(), SessionState::DeviceDetected(second));
    }

    #[test]
    fn handles_connection_timeout() {
        let info = test_connection(DeviceType::IOS);

        assert_eq!(
            transition(
                &SessionState::Connecting(info),
                SessionEvent::ConnectionTimedOut,
            ),
            Ok(SessionState::Failed {
                connection: info,
                reason: "Connection timed out".to_string(),
            })
        );
    }

    #[test]
    fn retries_failed_connection_preserving_device_and_transport() {
        let info = ConnectionInfo {
            device: DeviceType::IOS,
            transport: TransportKind::WifiDirect,
        };
        let failed = SessionState::Failed {
            connection: info,
            reason: "Connection timed out".to_string(),
        };

        assert_eq!(
            transition(&failed, SessionEvent::RetryConnection),
            Ok(SessionState::Connecting(info))
        );
    }

    #[test]
    fn rejects_retry_when_connected() {
        let info = test_connection(DeviceType::IOS);

        assert_eq!(
            transition(
                &SessionState::Connected(info),
                SessionEvent::RetryConnection
            ),
            Err(TransitionError::InvalidTransition {
                from: SessionState::Connected(info),
                event: "RetryConnection",
            })
        );
    }

    #[test]
    fn rejects_retry_when_disconnected() {
        assert_eq!(
            transition(&SessionState::Disconnected, SessionEvent::RetryConnection),
            Err(TransitionError::InvalidTransition {
                from: SessionState::Disconnected,
                event: "RetryConnection",
            })
        );
    }

    #[test]
    fn rejects_retry_when_detected_or_connecting() {
        let info = test_connection(DeviceType::Android);

        assert!(
            transition(
                &SessionState::DeviceDetected(info),
                SessionEvent::RetryConnection,
            )
            .is_err()
        );

        assert!(
            transition(
                &SessionState::Connecting(info),
                SessionEvent::RetryConnection,
            )
            .is_err()
        );
    }

    #[test]
    fn manager_retries_failed_connection_and_preserves_state_on_invalid_retry() {
        let mut manager = SessionManager::new();
        let info = ConnectionInfo {
            device: DeviceType::Android,
            transport: TransportKind::Bluetooth,
        };

        // Invalid retry while Disconnected should fail and leave state unchanged.
        assert!(manager.handle_event(SessionEvent::RetryConnection).is_err());
        assert_eq!(*manager.state(), SessionState::Disconnected);

        // Move through Detected -> Connecting -> Failed.
        manager
            .handle_event(SessionEvent::DeviceDetected(info))
            .unwrap();
        manager.handle_event(SessionEvent::StartConnection).unwrap();
        manager
            .handle_event(SessionEvent::ConnectionFailed(
                "Handshake error".to_string(),
            ))
            .unwrap();

        // Retry should move back to Connecting with the exact same ConnectionInfo.
        manager.handle_event(SessionEvent::RetryConnection).unwrap();
        assert_eq!(*manager.state(), SessionState::Connecting(info));
    }
}
