package com.czunigag.mediaserver.adapters.subs;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class OpenSubtitlesHasher {
  private OpenSubtitlesHasher() {}

  public static String movieHash(File file) throws Exception {
    long size = file.length();
    long hash = size;
    byte[] buf = new byte[64 * 1024];

    try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
      // first 64k
      raf.readFully(buf);
      hash += sum64(buf);

      // last 64k
      long pos = Math.max(0, size - 64 * 1024);
      raf.seek(pos);
      raf.readFully(buf);
      hash += sum64(buf);
    }
    hash = hash & 0xFFFFFFFFFFFFFFFFL; // unsigned 64
    return String.format("%016x", hash); // exactly 16 lowercase hex chars
  }

  private static long sum64(byte[] buf) {
    long sum = 0;
    ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i + 8 <= buf.length; i += 8) sum += bb.getLong(i);
    return sum;
  }
}