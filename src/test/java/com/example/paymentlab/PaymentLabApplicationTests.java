package com.example.paymentlab;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(PostgresTestContainerConfig.class)
class PaymentLabApplicationTests {

	@Test
	void contextLoads() {
	}

}
