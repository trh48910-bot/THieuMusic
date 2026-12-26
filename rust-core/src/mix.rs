//! Volume and fade-in applied to the interleaved stereo PCM before it reaches Android.
use jni::objects::{JClass, JShortArray};
use jni::sys::jint;
use jni::JNIEnv;

/// `done` and `fade` count stereo frames. The ramp goes from 10% to 100%.
fn apply(pcm: &mut [i16], percent: i32, done: usize, fade: usize) {
    let level = percent.clamp(0, 400) as f32 / 100.0;
    for (i, frame) in pcm.chunks_mut(2).enumerate() {
        let pos = done + i;
        let ramp = if pos < fade { 0.1 + 0.9 * pos as f32 / fade as f32 } else { 1.0 };
        for s in frame {
            // Float to int casts saturate, so boosting clips instead of wrapping.
            *s = (*s as f32 * level * ramp) as i16;
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeApplyGain(
    env: JNIEnv,
    _class: JClass,
    array: JShortArray,
    len: jint,
    percent: jint,
    done: jint,
    fade: jint,
) {
    let mut pcm = vec![0i16; len.max(0) as usize];
    if env.get_short_array_region(&array, 0, &mut pcm).is_ok() {
        apply(&mut pcm, percent, done.max(0) as usize, fade.max(0) as usize);
        let _ = env.set_short_array_region(&array, 0, &pcm);
    }
}

#[cfg(test)]
mod tests {
    use super::apply;

    #[test]
    fn fade_and_boost() {
        let mut a = [1000i16; 4];
        apply(&mut a, 100, 0, 10);
        assert_eq!(a[0], 100);
        let mut b = [30000i16, -30000];
        apply(&mut b, 200, 5, 0);
        assert_eq!(b, [i16::MAX, i16::MIN]);
    }
}
