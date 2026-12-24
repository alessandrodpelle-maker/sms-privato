//! sms_core: tutta la logica non-UI di SMS Privato, compilata per arm64-v8a
//! e caricata da Kotlin con `System.loadLibrary("sms_core")`.

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
mod backup;
pub mod e2e;
pub mod mms;
pub mod otp;
pub mod phone;
pub mod segments;
pub mod spam;
pub mod store;

#[cfg(target_os = "android")]
mod jni_bridge;
