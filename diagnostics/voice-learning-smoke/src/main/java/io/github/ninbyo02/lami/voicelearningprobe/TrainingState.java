package io.github.ninbyo02.lami.voicelearningprobe;

import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;

/** Fixed-fixture checkpoint. The fingerprint binds model, input, initial TTL and optimizer. */
final class TrainingState {
    static final int COUNT=12800;
    static final int BODY_BYTES=56+COUNT*12;
    final long step;
    final byte[] fingerprint;
    final float[] ttl,m,v;

    TrainingState(long step,byte[] fingerprint,float[] ttl,float[] m,float[] v) {
        this.step=step;this.fingerprint=fingerprint.clone();this.ttl=ttl;this.m=m;this.v=v;
        if (step<0 || step>1_000_000_000L || fingerprint.length!=32 || ttl.length!=COUNT || m.length!=COUNT || v.length!=COUNT)
            throw new IllegalArgumentException("checkpoint dimensions/step");
        for (int i=0;i<COUNT;i++) if (!Float.isFinite(ttl[i]) || !Float.isFinite(m[i]) || !Float.isFinite(v[i]) || v[i]<0)
            throw new IllegalArgumentException("nonfinite/negative optimizer state");
        for (int row=0;row<50;row++) {
            double squared=0;for (int j=0;j<256;j++) squared+=(double)ttl[row*256+j]*ttl[row*256+j];
            if (Math.abs(Math.sqrt(squared)-1)>1e-3) throw new IllegalArgumentException("TTL row normalization");
        }
    }

    TrainingState update(float[] gradient,double learningRate) {
        if (gradient.length!=COUNT) throw new IllegalArgumentException("gradient shape");
        double norm=0;
        for (float g:gradient) {if (!Float.isFinite(g)) throw new IllegalArgumentException("nonfinite gradient");norm+=(double)g*g;}
        float clip=(float)Math.min(1,5/(Math.sqrt(norm)+1e-6));
        float[] next=new float[COUNT],first=new float[COUNT],second=new float[COUNT];
        double bias1=1-Math.pow(.9,step+1),bias2=1-Math.pow(.999,step+1);
        for (int i=0;i<COUNT;i++) {
            float g=gradient[i]*clip;
            first[i]=.9f*m[i]+.1f*g;second[i]=.999f*v[i]+.001f*g*g;
            next[i]=ttl[i]-(float)(learningRate*(first[i]/bias1)/(Math.sqrt(second[i]/bias2)+1e-8));
        }
        for (int row=0;row<50;row++) {
            double sum=0;for (int j=0;j<256;j++) sum+=(double)next[row*256+j]*next[row*256+j];
            float length=(float)Math.max(Math.sqrt(sum),1e-8);
            for (int j=0;j<256;j++) next[row*256+j]/=length;
        }
        return new TrainingState(step+1,fingerprint,next,first,second);
    }

    byte[] encode() throws Exception {
        ByteBuffer body=ByteBuffer.allocate(BODY_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        body.putInt(0x32544d4c).putInt(2).putInt(COUNT).putInt(0).putLong(step).put(fingerprint);
        for (float[] array:new float[][]{ttl,m,v}) for (float value:array) body.putFloat(value);
        ByteBuffer all=ByteBuffer.allocate(BODY_BYTES+32);all.put(body.array()).put(digest(body.array()));return all.array();
    }

    static TrainingState read(File file,byte[] expectedFingerprint) throws Exception {
        if (file.length()!=BODY_BYTES+32) throw new IllegalArgumentException("checkpoint size");
        byte[] all=Files.readAllBytes(file.toPath());
        if (all.length!=BODY_BYTES+32) throw new IllegalArgumentException("checkpoint size");
        byte[] body=Arrays.copyOf(all,BODY_BYTES);
        if (!MessageDigest.isEqual(digest(body),Arrays.copyOfRange(all,BODY_BYTES,all.length)))
            throw new IllegalArgumentException("checkpoint digest mismatch");
        ByteBuffer data=ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        if (data.getInt()!=0x32544d4c || data.getInt()!=2 || data.getInt()!=COUNT || data.getInt()!=0)
            throw new IllegalArgumentException("checkpoint version/dimensions");
        long step=data.getLong();byte[] fingerprint=new byte[32];data.get(fingerprint);
        if (!MessageDigest.isEqual(fingerprint,expectedFingerprint)) throw new IllegalArgumentException("checkpoint model/input/optimizer mismatch");
        float[][] arrays=new float[3][COUNT];for (float[] array:arrays) for (int i=0;i<COUNT;i++) array[i]=data.getFloat();
        return new TrainingState(step,fingerprint,arrays[0],arrays[1],arrays[2]);
    }

    static void atomicWrite(File file,byte[] data) throws Exception {
        File temporary=new File(file.getParentFile(),file.getName()+".tmp");
        try (FileOutputStream stream=new FileOutputStream(temporary)) {stream.write(data);stream.getFD().sync();}
        Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        FileDescriptor directory=Os.open(file.getParent(),OsConstants.O_RDONLY,0);
        try {Os.fsync(directory);} finally {Os.close(directory);}
    }

    static byte[] digest(byte[] data) throws Exception {return MessageDigest.getInstance("SHA-256").digest(data);}
    static byte[] fileDigest(File file) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try (FileInputStream stream=new FileInputStream(file)) {
            byte[] block=new byte[1024*1024];int length;
            while ((length=stream.read(block))!=-1) digest.update(block,0,length);
        }
        return digest.digest();
    }
    static String hex(byte[] bytes) {
        StringBuilder text=new StringBuilder();for (byte value:bytes) text.append(String.format("%02x",value&255));return text.toString();
    }
    static byte[] floats(float[] values) {
        ByteBuffer bytes=ByteBuffer.allocate(values.length*4).order(ByteOrder.LITTLE_ENDIAN);bytes.asFloatBuffer().put(values);return bytes.array();
    }
    static float[] readFloats(File file) throws Exception {
        byte[] bytes=Files.readAllBytes(file.toPath());if (bytes.length%4!=0) throw new IllegalArgumentException("float file size");
        float[] values=new float[bytes.length/4];ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values);return values;
    }
}
