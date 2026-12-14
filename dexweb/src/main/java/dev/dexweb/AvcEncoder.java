package dev.dexweb;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

final class AvcEncoder implements AutoCloseable {
    private final MediaCodec codec;
    private final Surface surface;
    private final AvcMp4 mux;
    private final int fps;
    private boolean hasVideo;

    AvcEncoder(int w, int h, int fps, int bitrate) throws Exception {
        this.fps = fps;
        mux = new AvcMp4(w, h, fps);
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        // Surface encoders may otherwise stop emitting on a static desktop.
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / fps);
        MediaCodec chosen = null;
        Surface input = null;
        StringBuilder failures = new StringBuilder();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || !info.isHardwareAccelerated() || info.isAlias()) continue;
            MediaCodec attempt = null;
            Surface candidate = null;
            try {
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
                if (!caps.getVideoCapabilities().areSizeAndRateSupported(w, h, fps)) continue;
                attempt = MediaCodec.createByCodecName(info.getName());
                attempt.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                candidate = attempt.createInputSurface();
                attempt.start();
                chosen = attempt;
                input = candidate;
                break;
            } catch (Exception e) {
                failures.append(info.getName()).append(' ').append(e.getMessage()).append("; ");
                if (candidate != null) candidate.release();
                if (attempt != null) attempt.release();
            }
        }
        if (chosen == null) throw new IllegalStateException("Không có encoder H.264 phần cứng cho "
                + w + " × " + h + " ở " + fps + " FPS. " + failures);
        codec = chosen;
        surface = input;
    }

    Surface surface() { return surface; }
    String name() { return codec.getName(); }

    void requestKeyframe() {
        Bundle params = new Bundle();
        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        codec.setParameters(params);
    }

    void drain(DataOutputStream out, Wire.Guard guard) throws Exception {
        MediaCodec.BufferInfo packet = new MediaCodec.BufferInfo();
        long sampleStart = System.nanoTime();
        long firstKeyDeadline = sampleStart + 12_000_000_000L;
        long priorPts = -1;
        long frames = 0, bytes = 0, gaps = 0, ageSumUs = 0, ageSamples = 0;
        while (guard.active()) {
            if (!hasVideo && System.nanoTime() >= firstKeyDeadline) {
                throw new IllegalStateException("Không có khung H.264 đầu tiên sau 12 giây. Kiểm tra display và MediaCodec.");
            }
            int index = codec.dequeueOutputBuffer(packet, 80_000);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = codec.getOutputFormat();
                for (String key : new String[]{"csd-0", "csd-1"}) {
                    ByteBuffer data = format.getByteBuffer(key);
                    if (data != null) {
                        byte[] buffer = new byte[data.remaining()];
                        data.get(buffer);
                        mux.parameters(buffer);
                    }
                }
            } else if (index >= 0) {
                byte[] data = null;
                try {
                    if (packet.size > Wire.MAX_PACKET - 1024) throw new IllegalStateException("Access unit vượt giới hạn.");
                    if (packet.size > 0) {
                        ByteBuffer source = codec.getOutputBuffer(index);
                        source.position(packet.offset);
                        source.limit(packet.offset + packet.size);
                        data = new byte[packet.size];
                        source.get(data);
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
                if (data != null && guard.active()) {
                    if ((packet.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        mux.parameters(data);
                    } else {
                        long drainedUs = System.nanoTime() / 1000L;
                        long ageUs = drainedUs - packet.presentationTimeUs;
                        long captureUs = ageUs >= 0 && ageUs < 2_000_000 ? packet.presentationTimeUs : -1;
                        long mediaTicks = mux.nextFrameTicks();
                        boolean key = (packet.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        byte[] sample = mux.sample(data, key, packet.presentationTimeUs);
                        byte[] init = mux.takeInit();
                        if (init != null) {
                            Wire.send(out, Wire.CONFIG, mux.codec().getBytes(StandardCharsets.US_ASCII));
                            Wire.send(out, Wire.CONFIG, init);
                        }
                        if (sample != null) {
                            hasVideo = true;
                            Wire.sendTimedFrame(out, key, captureUs, mediaTicks, sample);
                            frames++;
                            bytes += data.length;
                            if (captureUs >= 0) {
                                ageSumUs += ageUs;
                                ageSamples++;
                            }
                            if (priorPts >= 0) {
                                long nominalSteps = Math.round((packet.presentationTimeUs - priorPts) * fps / 1_000_000.0);
                                gaps += Math.max(0, nominalSteps - 1);
                            }
                            priorPts = packet.presentationTimeUs;
                        }
                    }
                }
                if ((packet.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            long now = System.nanoTime();
            if (now - sampleStart >= 2_000_000_000L) {
                double elapsed = (now - sampleStart) / 1_000_000_000.0;
                String status = String.format(Locale.ROOT, "%.1f FPS · %.2f Mbps · %d khoảng trống PTS · Surface→output %s",
                        frames / elapsed, bytes * 8 / elapsed / 1_000_000, gaps,
                        ageSamples == 0 ? "N/A" : String.format(Locale.ROOT, "%.1f ms", ageSumUs / (ageSamples * 1000.0)));
                Wire.send(out, Wire.STATS, status.getBytes(StandardCharsets.UTF_8));
                sampleStart = now;
                frames = bytes = gaps = ageSumUs = ageSamples = 0;
            }
        }
    }

    @Override public void close() {
        try { codec.stop(); } catch (IllegalStateException ignored) { }
        codec.release();
        surface.release();
    }
}
