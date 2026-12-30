package com.aiagent.demo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public class FileSystemTools {

	@Tool(name = "getFolderSize", description = "주어진 경로 폴더의 전체 용량(하위 폴더 포함, 바이트)을 반환한다")
	public String getFolderSize(@ToolParam(description = "조회할 폴더의 경로") String path) {
		String result;
		try {
			// 경로가 없거나 접근할 수 없으면 readAttributes가 NoSuchFileException 등을 던진다
			if (!Files.readAttributes(Path.of(path), BasicFileAttributes.class).isDirectory()) {
				throw new NotDirectoryException(path);
			}
			AtomicLong total = new AtomicLong();
			// 읽을 수 없는 파일/폴더는 건너뛰고 계속 합산한다
			Files.walkFileTree(Path.of(path), new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
					total.addAndGet(attrs.size());
					return FileVisitResult.CONTINUE; // 접근에 실패한 경우 해당 파일/폴더를 건너뛰고 나머지 탐색을 지속한다 
				}

				@Override
				public FileVisitResult visitFileFailed(Path file, IOException e) {
					return FileVisitResult.CONTINUE;
				}
			});
			result = total.get() + " bytes";
		}
		catch (IOException | InvalidPathException e) {
			log("getFolderSize", path, "error: " + e);
			// 예외를 던져야 MCP 응답이 isError=true가 된다. 메시지만 전달되므로 예외 이름까지 담는다
			throw new IllegalArgumentException(e.toString(), e);
		}
		return log("getFolderSize", path, result);
	}

	@Tool(name = "listSubdirectories", description = "주어진 경로 바로 아래의 하위 폴더 목록을 반환한다")
	public String listSubdirectories(@ToolParam(description = "조회할 폴더의 경로") String path) {
		String result;
		try (Stream<Path> entries = Files.list(Path.of(path))) {
			result = entries.filter(Files::isDirectory)
				.map(p -> p.getFileName().toString())
				.sorted()
				.collect(Collectors.joining(", ", "[", "]"));
		}
		catch (IOException | UncheckedIOException | InvalidPathException e) {
			log("listSubdirectories", path, "error: " + e);
			throw new IllegalArgumentException(e.toString(), e);
		}
		return log("listSubdirectories", path, result);
	}

	@Tool(name = "getFileMetadata", description = "주어진 경로 파일의 메타데이터(크기, 종류, 생성/수정/접근 시각)를 반환한다")
	public String getFileMetadata(@ToolParam(description = "조회할 파일의 경로") String path) {
		String result;
		try {
			BasicFileAttributes a = Files.readAttributes(Path.of(path), BasicFileAttributes.class);
			result = "size=" + a.size() + " bytes, type="
					+ (a.isDirectory() ? "directory" : a.isRegularFile() ? "file" : a.isSymbolicLink() ? "symlink" : "other")
					+ ", created=" + a.creationTime() + ", modified=" + a.lastModifiedTime() + ", accessed="
					+ a.lastAccessTime();
		}
		catch (IOException | InvalidPathException e) {
			log("getFileMetadata", path, "error: " + e);
			throw new IllegalArgumentException(e.toString(), e);
		}
		return log("getFileMetadata", path, result);
	}

	// stdout은 MCP 메시지 전용이므로 실행 기록은 stderr(-> stderr.log)에 남긴다
	private static String log(String tool, String input, String result) {
		System.err.println("[" + tool + "] input=" + input + ", result=" + result);
		return result;
	}

}
