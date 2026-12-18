package sonmal.realtime;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "sonmal") // sonmal.agent 도 같은 앱에서 뜬다
public class RealtimeApplication {

	public static void main(String[] args) {
		// 일부 Windows PC 에서 listen 이 가끔 WSAEFAULT(Bad address)로 깨진다. IPv4 전용이면 덜하다. 테스트는 build.gradle 에서 같은 값.
		System.setProperty("java.net.preferIPv4Stack", "true");
		SpringApplication.run(RealtimeApplication.class, args);
	}

}
