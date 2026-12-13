package com.chatchat.api.runtime.coding.nativecline;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class NativeShellSwitchTest {
    @TempDir Path directory;

    @Test
    void readsTheCurrentSwitchForEachGrantAndKeepsExistingConfigurationsCompatible() throws Exception {
        Path path = directory.resolve("shell");
        assertThat(NativeS3CodingAdapter.openCodeShellAvailable(true, "")).isTrue();
        assertThat(NativeS3CodingAdapter.openCodeShellAvailable(true, path.toString())).isFalse();
        Files.writeString(path, "on\n");
        assertThat(NativeS3CodingAdapter.openCodeShellAvailable(true, path.toString())).isTrue();
        assertThat(NativeS3CodingAdapter.openCodeShellAvailable(false, path.toString())).isFalse();
        Files.writeString(path, "off\n");
        assertThat(NativeS3CodingAdapter.openCodeShellAvailable(true, path.toString())).isFalse();
        Files.writeString(path, "on-but-not-an-operator-setting\n");
        assertThat(NativeS3CodingAdapter.openCodeShellAvailable(true, path.toString())).isFalse();
    }
}
