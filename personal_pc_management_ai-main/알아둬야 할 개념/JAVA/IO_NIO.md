# 참고한 책 제목 : 이것이 자바다

## 목적

- 파일 시스템을 건드리는 작업을 위해 Java의 IO, NIO개념을 알아야 함

## 내용

java.io 패키지와 java.nio.file 패키지는
파일과 디렉토리 정보를 가진 File(Java.io), Files(java.nio.file) 클래스가 제공됨

Files는 File을 개선한 클래스이다

Java.nio.file의 패키지는 java.io의 제한을 극복한다

File 객체 생성 할때 실제로 파일이나 디렉토리가 생성되는것은 아니다
File 객체 생성때 준 경로가 실제로 없거나 존재하지 얂는 파일이여도 예외는 던지지 않는다
File클래스의 exists() 함수로 존재 여부를 확인하는 기능이 제공된다(있으면 true, 없으면 false)
false일 경우 다음의 메서드로 생성이 가능하다
- Boolean createdNewFile() : 파일 생성
- Boolean mkdir() : 디렉토리 생성
- Boolean mkdirs() : 경로상에 없는 모든 디렉토리 생성
true일 경우 다음 메서드 사용이 가능하다 (메서드 설명은 이름만으로도 파악 가능하므로 안씀)
- Boolean delete()
- Boolean canExecute()
- Boolean canRead()
- Boolean canWrite()
- String getName()
- String getParent()
- File getParentFile()
- String getPath()
- Boolean isDirectory()
- Boolean isFile()
- Boolean isHidden()
- Long lastModified()
- Long length() : 파일 크기 리턴
- String[] list() : 디렉토리에 있는 파일 및 하위 디렉토리(재귀적으로는 X) 목록을 String 배열로 리턴
- String[] list(FilenameFilter filter) : 디렉토리에 있는 파일 및 하위 디렉토리 중 FilenameFilter에 맞는건만 String 배열로 리턴
- File[] listFiles() : 디렉토리에 있는 파일 및 하위 디렉토리 전부 File배열로 리턴
- File[] listFiles(FilenameFilter filter) : 
디렉토리에 있는 파일 및 하위 디렉토리 중 FilenameFilter에 맞는건만 File배열로 리턴

Files 클래스는 정적 메서드로 되어 있어 객체로 만들 필요가 없다
해당 메서드는 운영체제의 파일 시스템에게 파일 작업을 수행하도록 위임한다

이 메서드들은 매개변수로 Path객체를 받는다
Path객체는 파일이나 디렉토리를 찾기 위한 경로 정보를 가지며, 정적 메서드인 get()으로 얻을 수 있다
예시
Path path = Paths.get(String first, String... more)
매개변수는 파일 경로를 넣으며
한번에 다 넣어도 되고, 상위 디렉토리 하위 디렉토리로 나눠 지정도 가능하다

probeContentType 메서드는 파일 확장명에 따른 파일 유형을 리턴한다
(.txt의 경우 text/plain, .jpg의 경우 image/jpeg)

Files는 입출력 스트림 없이 파일 데이터 쉽게 읽고 쓸 수 있다
writeString()은 문자열을 파일에 저장
readString()은 텍스트 파일 내용 전부 읽고 String으로 리턴

Java.io와 Java.nio의 차이는 이렇다

| 구분 | IO | NIO
| 입출력 방식 | 스트림 방식(단방향) | 채널 방식 (양방향)
| 버퍼 양식 | 논 버퍼 | 버퍼 |
| 비동기 방식 | 지원 X | 지원 |

스트림 vs 채널
IO는 스트림 방식이고 입력, 출력 스트림으로 구분된다
그래서 데이터를 읽기 위해 입력 스트림을
데이터를 출력하기 위해 출력 스트림이 필요하다
읽고 저장 모두 한다면 FileInputStream, FileOutputStream 각각 별도로 만들어야 한다
NIO는 채널 방식이다
스트림과 달리 양방향을 지원하기 때문에 입력, 출력 별도로 만들 필요가 없다
데이터를 읽고 저장 모두 한다면 FileChannel 하나만 생성하면 된다

논 버퍼 vs 버퍼
IO에서 출력 스트림이 1바이트를 쓰면 입력 스트림에서 1바이트를 읽는다
이런 시스템은 느리다
그래서 스트림방식 말고 버퍼방식을 사용하여 복수개의 바이트를 한꺼번에 입력받고 출력하는것이 가능해서 빠르다
그래서 IO는 버퍼를 제공하는 보조 스트림인 BufferedInputStream, BufferedOutputStream을 연결해서 쓸때가 있다
NIO는 기본적으로 버퍼를 쓰기때문에 IO보다 입출력 성능이 좋다
채널은 버퍼에 저장된 데이터를 출력하고 입력된 데이터를 버퍼에 저장한다

IO는 스트림에서 입력된 데이터를 따로 저장하지 않으면 입력된 데이터의 위치를 이동하면서 자유롭게 읽을 수 없다
NIO는 데이터를 무조건 버퍼에 저장하기 때문에 버퍼 안에서 위치를 이동하며 자유롭게 읽을 수 있다

IO vs NIO
NIO는 스레드풀을 이용한 비동기 처리가 가능해서 스레드를 효과적으로 재사용이 가능하다는 큰 장점이 존재
또한 운영체제의 버퍼를 이용한 입출력이 가능하기 때문에 입출력 성능이 향상된다
NIO는 처리 작업 수가 많고 오래 걸리지 않는 경우에 사용하는것이 좋고
반대로 처리 작업 수가 적고 대용량이며 순차적 처리가 필요한 경우에는 IO가 적합하다
NIO로 할 경우 버퍼 크기가 문제가 되기 때문이다

파일과 디렉토리
IO는 파일 속성을 읽기 위해 File 클래스만 제공되지만 NIO는 더 다양한 파일의 속성 정보를 제공하는 java.nio.file, java.nio.file.attribute가 있다 

Path 클래스는 IO의 java.io에 대응되는 NIO 인터페이스다
NIO에서 파일경로저장을 위해 Path를 사용하므로 사용법을 익혀둬야한다
Path 구현 객체를 얻기 위해 java.nio.file.Paths패키지의 get()메서드를 쓴다

운영체제 파일 시스템은 FileSystem 인터페이스를 통해 접근이 가능하다
FileSystem 구현 객체는 FileSystems의 정적 메서드인 getDefault()를 호출하면 얻을 수 있다

FileStore는 드라이버를 표현한 객체이다

Files클래스는 파일과 디렉토리 생성 및 삭제, 그리고 이들을 읽는 메서드를 제공한다
여기서 속성은 파일이나 디렉토리가 숨김인지, 디렉토리인지, 크기가 어떻게 되는지, 소유자가 누구인지에 대한 정보이다
