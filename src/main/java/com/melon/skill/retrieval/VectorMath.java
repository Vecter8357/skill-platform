package com.melon.skill.retrieval;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class VectorMath {
    private VectorMath() {}
    public static byte[] encode(float[] values) {
        ByteBuffer buffer = ByteBuffer.allocate(values.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (float value : values) buffer.putFloat(value);
        return buffer.array();
    }
    public static float[] decode(byte[] value) {
        if (value == null || value.length % Float.BYTES != 0) throw new IllegalArgumentException("向量格式无效");
        ByteBuffer buffer = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        float[] result = new float[value.length / Float.BYTES];
        for (int i=0;i<result.length;i++) result[i] = buffer.getFloat();
        return result;
    }
    public static double cosine(float[] left, float[] right) {
        if (left.length != right.length || left.length == 0) return 0;
        double dot=0,n1=0,n2=0;
        for(int i=0;i<left.length;i++){ dot += (double)left[i]*right[i]; n1 += (double)left[i]*left[i]; n2 += (double)right[i]*right[i]; }
        return n1==0 || n2==0 ? 0 : dot / Math.sqrt(n1*n2);
    }
}
