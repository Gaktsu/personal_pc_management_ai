package com.aiagent.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileSystemToolsTests {

	@Test
	void toolsReportSizeSubdirsAndMetadata(@TempDir Path dir) throws Exception {
		Files.createDirectories(dir.resolve("b/inner"));
		Files.createDirectory(dir.resolve("a"));
		Files.writeString(dir.resolve("f.txt"), "12345");
		Files.writeString(dir.resolve("b/inner/g.txt"), "123");

		FileSystemTools tools = new FileSystemTools();
		assertThat(tools.getFolderSize(dir.toString())).isEqualTo("8 bytes");
		assertThat(tools.listSubdirectories(dir.toString())).isEqualTo("[a, b]");
		assertThat(tools.getFileMetadata(dir.resolve("f.txt").toString())).startsWith("size=5 bytes, type=file");
	}

	@Test
	void toolsThrowForBadPaths(@TempDir Path dir) throws Exception {
		String file = Files.writeString(dir.resolve("f.txt"), "12345").toString();
		String missing = dir.resolve("nope").toString();
		String invalid = "bad\0path";

		FileSystemTools tools = new FileSystemTools();
		assertFails(() -> tools.getFolderSize(file), "NotDirectoryException");
		assertFails(() -> tools.listSubdirectories(file), "NotDirectoryException");
		assertFails(() -> tools.getFolderSize(missing), "NoSuchFileException");
		assertFails(() -> tools.listSubdirectories(missing), "NoSuchFileException");
		assertFails(() -> tools.getFileMetadata(missing), "NoSuchFileException");
		assertFails(() -> tools.getFolderSize(invalid), "InvalidPathException");
		assertFails(() -> tools.listSubdirectories(invalid), "InvalidPathException");
		assertFails(() -> tools.getFileMetadata(invalid), "InvalidPathException");
	}

	private static void assertFails(ThrowingCallable call, String cause) {
		assertThatThrownBy(call).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(cause);
	}

}
