package io.github.xsend.core;

import java.io.IOException;
import java.io.InputStream;

public interface SourceFile {
    String getId();
    String getRelativePath();
    long getSize();
    InputStream open() throws IOException;
}
