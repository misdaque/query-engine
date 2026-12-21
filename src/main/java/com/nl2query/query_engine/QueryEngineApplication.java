package com.nl2query.query_engine;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Starts the Spring Boot application. Spring scans this package and its subpackages to discover
 * the controllers, services, and configuration that make up the query engine.
 */
@SpringBootApplication
public class QueryEngineApplication {

	// Starts the Spring Boot application.
	public static void main(String[] args) {
		SpringApplication.run(QueryEngineApplication.class, args);
	}

}
