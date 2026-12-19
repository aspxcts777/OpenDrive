use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong, jstring};

use crate::connection::{ConnectionInfo, SessionEvent, TransportKind};
use crate::detection::classifier::{DeviceIdentity, DeviceType, classify_device};
use crate::ffi::callbacks::runtime;
use crate::protocols::android_auto::AndroidAutoStage;
use crate::protocols::carplay::CarPlayStage;

fn read_optional_string(env: &mut JNIEnv, value: JString) -> Option<String> {
    if value.is_null() {
        return None;
    }
    match env.get_string(&value) {
        Ok(s) => Some(s.into()),
        Err(_) => {
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            None
        }
    }
}

fn new_jstring(env: &JNIEnv, value: &str) -> jstring {
    match env.new_string(value) {
        Ok(s) => s.into_raw(),
        Err(_) => {
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            env.new_string("")
                .map(|s| s.into_raw())
                .unwrap_or(std::ptr::null_mut())
        }
    }
}

fn lock_runtime() -> std::sync::MutexGuard<'static, crate::ffi::callbacks::EngineRuntime> {
    runtime().lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn guard_jni<F, R>(default: R, f: F) -> R
where
    F: FnOnce() -> R,
{
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or(default)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_initialize(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    guard_jni(JNI_FALSE, || {
        let mut rt = lock_runtime();
        rt.initialized = true;
        rt.record_event("NativeEngine initialized");
        JNI_TRUE
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_getEngineVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    guard_jni(std::ptr::null_mut(), || new_jstring(&env, env!("CARGO_PKG_VERSION")))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_classifyUsbDevice(
    mut env: JNIEnv,
    _class: JClass,
    vendor_id: jint,
    product_id: jint,
    manufacturer: JString,
    product: JString,
) -> jint {
    guard_jni(0, || {
        let identity = DeviceIdentity {
            vendor_id: if vendor_id >= 0 {
                Some(vendor_id as u16)
            } else {
                None
            },
            product_id: if product_id >= 0 {
                Some(product_id as u16)
            } else {
                None
            },
            manufacturer: read_optional_string(&mut env, manufacturer),
            product: read_optional_string(&mut env, product),
        };
        classify_device(&identity).code()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_onDeviceDetected(
    _env: JNIEnv,
    _class: JClass,
    device_type_code: jint,
    transport_code: jint,
) -> jint {
    guard_jni(-1, || {
        let device = DeviceType::from_code(device_type_code);
        let Some(transport) = TransportKind::from_code(transport_code) else {
            return -1;
        };
        let info = ConnectionInfo { device, transport };
        let mut rt = lock_runtime();
        match rt.handle_session_event(SessionEvent::DeviceDetected(info)) {
            Ok(()) => 0,
            Err(_) => -3,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_startConnection(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    guard_jni(JNI_FALSE, || {
        let mut rt = lock_runtime();
        if rt.handle_session_event(SessionEvent::StartConnection).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_onConnectionSucceeded(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    guard_jni(JNI_FALSE, || {
        let mut rt = lock_runtime();
        if rt
            .handle_session_event(SessionEvent::ConnectionSucceeded)
            .is_ok()
        {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_onConnectionFailed(
    mut env: JNIEnv,
    _class: JClass,
    reason: JString,
) -> jboolean {
    let reason_str = read_optional_string(&mut env, reason).unwrap_or_else(|| "Unknown failure".to_string());
    let mut rt = lock_runtime();
    if rt
        .handle_session_event(SessionEvent::ConnectionFailed(reason_str))
        .is_ok()
    {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_onConnectionTimedOut(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    let Ok(mut rt) = runtime().lock() else {
        return JNI_FALSE;
    };
    if rt
        .handle_session_event(SessionEvent::ConnectionTimedOut)
        .is_ok()
    {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_retryConnection(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    let Ok(mut rt) = runtime().lock() else {
        return JNI_FALSE;
    };
    if rt.handle_session_event(SessionEvent::RetryConnection).is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_onDeviceRemoved(
    _env: JNIEnv,
    _class: JClass,
    device_type_code: jint,
    transport_code: jint,
) -> jboolean {
    guard_jni(JNI_FALSE, || {
        let device = DeviceType::from_code(device_type_code);
        let Some(transport) = TransportKind::from_code(transport_code) else {
            return JNI_FALSE;
        };
        let info = ConnectionInfo { device, transport };
        let mut rt = lock_runtime();
        if rt
            .handle_session_event(SessionEvent::DeviceRemoved(info))
            .is_ok()
        {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_disconnect(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    guard_jni(JNI_FALSE, || {
        let mut rt = lock_runtime();
        if rt.handle_session_event(SessionEvent::Disconnect).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_getSessionStateCode(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    guard_jni(0, || lock_runtime().session.state_code())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_getActiveDeviceType(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    guard_jni(0, || {
        lock_runtime()
            .session
            .active_connection()
            .map(|c| c.device.code())
            .unwrap_or(0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_getActiveTransportKind(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    guard_jni(0, || {
        lock_runtime()
            .session
            .active_connection()
            .map(|c| c.transport.code())
            .unwrap_or(0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_getLastFailureReason(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    guard_jni(std::ptr::null_mut(), || {
        let reason = lock_runtime()
            .session
            .last_failure_reason()
            .map(|s| s.to_string())
            .unwrap_or_default();
        new_jstring(&env, &reason)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_updateCarPlayStage(
    mut env: JNIEnv,
    _class: JClass,
    stage_code: jint,
    detail: JString,
) {
    guard_jni((), || {
        let detail_str = read_optional_string(&mut env, detail).unwrap_or_default();
        let mut rt = lock_runtime();
        rt.update_carplay_stage(CarPlayStage::from_code(stage_code), &detail_str);
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_updateAndroidAutoStage(
    mut env: JNIEnv,
    _class: JClass,
    stage_code: jint,
    detail: JString,
) {
    guard_jni((), || {
        let detail_str = read_optional_string(&mut env, detail).unwrap_or_default();
        let mut rt = lock_runtime();
        rt.update_android_auto_stage(AndroidAutoStage::from_code(stage_code), &detail_str);
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_recordProtocolMetrics(
    _env: JNIEnv,
    _class: JClass,
    device_type_code: jint,
    video_frames: jlong,
    audio_packets: jlong,
    touch_events: jlong,
) {
    guard_jni((), || {
        let mut rt = lock_runtime();
        match DeviceType::from_code(device_type_code) {
            DeviceType::IOS => {
                rt.carplay.video_frames = video_frames.max(0) as u64;
                rt.carplay.audio_packets = audio_packets.max(0) as u64;
                rt.carplay.touch_events = touch_events.max(0) as u64;
            }
            DeviceType::Android => {
                rt.android_auto.video_frames = video_frames.max(0) as u64;
                rt.android_auto.audio_packets = audio_packets.max(0) as u64;
                rt.android_auto.touch_events = touch_events.max(0) as u64;
            }
            DeviceType::Unknown => {}
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_getProtocolTelemetrySnapshot(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    guard_jni(std::ptr::null_mut(), || {
        let summary = lock_runtime().telemetry_summary();
        new_jstring(&env, &summary)
    })
}
