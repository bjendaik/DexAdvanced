package dev.dexweb;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

final class PlaybackAudio implements AutoCloseable {
    static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int SAMPLES_PER_BLOCK = SAMPLE_RATE * CHANNELS / 25;
    private static final byte[] PREFIX = {'D', 'X', 'A', '1'};
    private final MediaProjection projection;
    private final AudioRecord recorder;
    private final Consumer<byte[]> sink;
    private final Runnable ended;
    private volatile boolean closed;
    private boolean started;
    private final MediaProjection.Callback stopped = new MediaProjection.Callback() {
        @Override public void onStop() { close(); }
    };

    @SuppressLint("MissingPermission") // AudioConsentActivity obtains RECORD_AUDIO before supplying a projection token.
    PlaybackAudio(Context context, Intent consent, Consumer<byte[]> sink, Runnable ended) {
        this.sink = sink;
        this.ended = ended;
        projection = context.getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK, consent);
        if (projection == null) throw new IllegalStateException("Android chưa cấp quyền thu âm thanh media.");
        try {
            var config = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            var format = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).setSampleRate(SAMPLE_RATE).build();
            int minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            recorder = new AudioRecord.Builder().setAudioPlaybackCaptureConfig(config).setAudioFormat(format)
                    .setBufferSizeInBytes(Math.max(minimum, SAMPLES_PER_BLOCK * 8)).build();
        } catch (RuntimeException error) {
            projection.stop();
            throw error;
        }
    }

    synchronized void start() {
        projection.registerCallback(stopped, new Handler(Looper.getMainLooper()));
        recorder.startRecording();
        if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IllegalStateException("Android chưa bắt đầu thu âm thanh media.");
        }
        new Thread(this::copy, "dex-web-playback-audio").start();
        started = true;
    }

    private void copy() {
        short[] samples = new short[SAMPLES_PER_BLOCK];
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            while (!closed) {
                int count = recorder.read(samples, 0, samples.length, AudioRecord.READ_BLOCKING);
                if (count <= 0) break;
                count -= count % CHANNELS;
                if (count == 0) continue;
                ByteBuffer packet = ByteBuffer.allocate(PREFIX.length + count * Short.BYTES).order(ByteOrder.LITTLE_ENDIAN);
                packet.put(PREFIX);
                packet.asShortBuffer().put(samples, 0, count);
                sink.accept(packet.array());
            }
        } catch (RuntimeException error) {
            if (!closed) Journal.add("Âm thanh DeX Web: " + ShellDisplay.describe(error));
        } finally {
            close();
            recorder.release();
            ended.run();
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop();
        } catch (RuntimeException error) {
            Journal.add("Dừng thu âm DeX Web: " + ShellDisplay.describe(error));
        }
        try {
            projection.unregisterCallback(stopped);
            projection.stop();
        } catch (RuntimeException error) {
            Journal.add("Đóng quyền thu âm DeX Web: " + ShellDisplay.describe(error));
        } finally {
            if (!started) recorder.release();
        }
    }
}
