package sonmal.realtime;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "sonmal") // sonmal.agent 도 같은 앱에서 뜬다
public class RealtimeApplication {

	public static void main(String[] args) {
		// Windows 에서 ONNX Runtime 을 올린 뒤 IPv6 이중 스택 소켓이 WSAEFAULT(10014)로 깨진다. 테스트는 build.gradle 에서 같은 값.
		System.setProperty("java.net.preferIPv4Stack", "true");
		SpringApplication.run(RealtimeApplication.class, args);
	}

}
