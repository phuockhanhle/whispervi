package com.phuockhanhle.whispervi

/** Where audio comes from: the microphone or a file. Always 16 kHz mono. */
interface AudioSource {
    /**
     * Both callbacks run on the source's own thread. [onEnd] is called once if the source
     * ends by itself, with a message if something went wrong.
     */
    fun start(onAudio: (FloatArray) -> Unit, onEnd: (String?) -> Unit)

    /** Returns once the last audio has been delivered. Must not be called from a callback. */
    fun stopAndWait()
}
