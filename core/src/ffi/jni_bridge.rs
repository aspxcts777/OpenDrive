use jni::JNIEnv;
use jni::objects::JClass;
use jni::sys::{JNI_TRUE, jboolean, jstring};

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_initialize(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    JNI_TRUE
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_opendrive_nativebridge_NativeEngine_getEngineVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let version = env!("CARGO_PKG_VERSION");

    match env.new_string(version) {
        Ok(java_string) => java_string.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
