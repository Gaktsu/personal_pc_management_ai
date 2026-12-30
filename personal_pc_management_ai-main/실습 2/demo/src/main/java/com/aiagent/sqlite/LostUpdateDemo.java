package com.aiagent.sqlite;

import java.io.BufferedReader;
import java.sql.Connection;
import java.sql.DriverManager;

// CounterWorker 프로세스 두 개로 같은 카운터를 동시에 증가시킨다
public class LostUpdateDemo {

	public static void main(String[] args) throws Exception {
		if (args.length != 1 || !args[0].matches("[12]")) {
			System.err.println("사용법: LostUpdateDemo 1(조회 후 저장) | 2(value = value + 1)");
			System.exit(1);
		}

		try (Connection connection = DriverManager.getConnection(CounterRepository.DB_URL)) {
			CounterRepository counter = new CounterRepository(connection);
			counter.reset();
			System.out.println("초기값: " + counter.read());

			// 1. 프로세스 두 개를 실행한다
			Process p1 = startWorker(args[0]);
			Process p2 = startWorker(args[0]);
			BufferedReader output1 = p1.inputReader();
			BufferedReader output2 = p2.inputReader();

			// 2. 둘 다 조회(준비)를 마칠 때까지 기다린다
			System.out.println(output1.readLine());
			System.out.println(output2.readLine());

			// 3. 입력을 닫아 둘 다 갱신을 시작하게 한다
			p1.getOutputStream().close();
			p2.getOutputStream().close();

			// 4. 둘 다 갱신을 마칠 때까지 기다린다
			System.out.println(output1.readLine());
			System.out.println(output2.readLine());

			System.out.println("최종값: " + counter.read());
		}
	}

	private static Process startWorker(String test) throws Exception {
		String classpath = System.getProperty("java.class.path");
		return new ProcessBuilder("java", "-cp", classpath, "com.aiagent.sqlite.CounterWorker", test)
			.redirectError(ProcessBuilder.Redirect.INHERIT) // 오류는 화면에 바로 보이게 한다
			.start();
	}

}
