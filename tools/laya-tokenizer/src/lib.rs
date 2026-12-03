use jni::JNIEnv;
use jni::objects::{JObject, JString};
use jni::sys::{jintArray, jlong};
use std::error::Error;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use tokenizers::Tokenizer;

type NativeResult<T> = Result<T, Box<dyn Error + Send + Sync>>;

fn with_jni<T>(
    env: &mut JNIEnv<'_>,
    fallback: T,
    action: impl FnOnce(&mut JNIEnv<'_>) -> NativeResult<T>,
) -> T {
    let message = match catch_unwind(AssertUnwindSafe(|| action(env))) {
        Ok(Ok(result)) => return result,
        Ok(Err(error)) => error.to_string(),
        Err(_) => "Laya tokenizer failed internally".to_owned(),
    };
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/IllegalStateException", message);
    }
    fallback
}

#[unsafe(no_mangle)]
extern "system" fn Java_io_github_ninbyo02_lami_laya_LayaTokenizer_nativeOpen(
    mut env: JNIEnv<'_>,
    _receiver: JObject<'_>,
    path: JString<'_>,
) -> jlong {
    with_jni(&mut env, 0, |env| {
        let path: String = env.get_string(&path)?.into();
        let tokenizer = Tokenizer::from_file(path)?;
        Ok(Box::into_raw(Box::new(tokenizer)) as jlong)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_io_github_ninbyo02_lami_laya_LayaTokenizer_nativeEncode(
    mut env: JNIEnv<'_>,
    _receiver: JObject<'_>,
    handle: jlong,
    text: JString<'_>,
) -> jintArray {
    with_jni(&mut env, ptr::null_mut(), |env| {
        // Kotlin serializes encoding and closing, so the handle lives throughout this call.
        let tokenizer =
            unsafe { (handle as *const Tokenizer).as_ref() }.ok_or("Laya tokenizer is closed")?;
        let text: String = env.get_string(&text)?.into();
        let ids = tokenizer.encode_fast(text, false)?;
        let ids: Vec<i32> = ids.get_ids().iter().map(|&id| id as i32).collect();
        let array = env.new_int_array(i32::try_from(ids.len())?)?;
        env.set_int_array_region(&array, 0, &ids)?;
        Ok(array.into_raw())
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_io_github_ninbyo02_lami_laya_LayaTokenizer_nativeClose(
    _env: JNIEnv<'_>,
    _receiver: JObject<'_>,
    handle: jlong,
) {
    if handle != 0 {
        // Called exactly once by the Kotlin owner for the handle allocated in nativeOpen.
        unsafe { drop(Box::from_raw(handle as *mut Tokenizer)) };
    }
}
