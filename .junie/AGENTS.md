# Developer Guide for p3d-web-ui

## 1. Build and Configuration Instructions

### Prerequisites

- **JDK**: Java 25 (OpenJDK 25). The build conventions (`buildSrc/src/main/groovy/p3d.java-conventions.gradle`) enforce
  Java toolchain language version 25.
- **Build Tool**: Gradle via the included wrapper (`gradlew` / `gradlew.bat`); the version is pinned in
  `gradle/wrapper/gradle-wrapper.properties` (currently 9.8.0).
- **Node.js**: Handled automatically by the Gradle frontend plugin (Node version `24.21.0` configured in
  `frontend/web-ui/build.gradle`).

### Module Architecture

The project is a multi-module Gradle project composed of:

- `:app` &mdash; The main Spring Boot executable application integrating backend services, APIs, and the frontend web
  UI. Owns the assembled Liquibase master changelog and the end-to-end integration tests, including
  `ApplicationModulesTest`, which verifies the Spring Modulith module boundaries.
- `:backend:core` &mdash; The domain, as Spring Modulith modules: the printer aggregate and its reactor (`core`),
  machine management (`management`), G-code file storage (`files`), print jobs (`jobs`), the farm scheduler
  (`scheduling`) and users and roles (`identity`). Persistence is Spring Data JPA on H2, with one Liquibase
  changelog per module.
- `:backend:terminal` &mdash; Reactor Netty-based asynchronous TCP communication and publisher queues for 3D printer
  hardware/firmware interaction.
- `:backend:api` &mdash; Spring WebFlux reactive REST and streaming APIs for printer control and monitoring.
- `:frontend:web-ui` &mdash; Thymeleaf pages with Vue 3 / TypeScript islands bundled by Vite and packaged into Spring
  Boot static resources via Gradle; also the security configuration and the OctoPrint upload emulation.
- `:gcode` &mdash; Portable G-code core in dependency-free Kotlin: tokenizer, block reader, checksums, encoders,
  firmware-reply decoders, the strict dialect, the builder DSL, and the generated Marlin command set.

### Build Commands

- **Full Project Build**:
  ```bash
  ./gradlew build
  ```
  *(On Windows PowerShell: `.\gradlew.bat build`)*

- **Build Specific Subproject**:
  ```bash
  ./gradlew :backend:core:assemble
  ./gradlew :app:assemble
  ```

- **Executable Jar**:
  ```bash
  ./gradlew :app:bootJar      # app/build/libs/app-0.0.1-SNAPSHOT.jar
  ```

- **Frontend Build & Asset Copy**:
  ```bash
  ./gradlew :frontend:web-ui:copyVueFiles
  ```

---

## 2. Testing Information

### Test Stack

- **Unit Testing**: JUnit 5 (JUnit Jupiter) configured via `useJUnitPlatform()` across all subprojects.
- **Integration Testing**: Spring Boot Test (`@SpringBootTest`), Spring Modulith Starter Test, and Liquibase Test.
- **Reactive Stream Verification**: Project Reactor Test (`StepVerifier`).

### Running Tests

- **Run all tests across all modules**:
  ```bash
  ./gradlew test
  ```

- **Run tests for a specific module**:
  ```bash
  ./gradlew :gcode:test
  ./gradlew :backend:core:test
  ./gradlew :frontend:web-ui:test
  ./gradlew :app:test
  ```

- **Run a specific test class**:
  ```bash
  ./gradlew :gcode:test --tests "org.qw3rtrun.p3d.g.code.core.token.GTokenizerTest"
  ./gradlew :backend:core:test --tests "org.qw3rtrun.p3d.core.TemperatureControlTest"
  ./gradlew :app:test --tests "org.qw3rtrun.p3d.ApplicationModulesTest"
  ```

- **Run a specific test method**:
  ```bash
  ./gradlew :backend:core:test --tests "*TemperatureControlTest.theFirstReportIsAChange"
  ```

- **Force re-execution of tests**:
  ```bash
  ./gradlew :backend:core:test --rerun
  ```

- **Frontend (Vitest) tests**: `check` runs them as `:frontend:web-ui:testFrontend` (`npm run test`
  on the plugin-managed Node in `frontend/web-ui/.node`), next to `checkFrontend` (`vue-tsc --noEmit`):
  ```bash
  ./gradlew :frontend:web-ui:testFrontend
  ./gradlew :frontend:web-ui:check
  ```

### Guidelines for Adding New Tests

1. **Test Location**: Place test classes under `<subproject>/src/test/java` or `<subproject>/src/test/kotlin` following
   matching package conventions (e.g. `org.qw3rtrun.p3d.*`).
2. **Standard Unit Test Structure**:
   ```java
   package org.qw3rtrun.p3d.core;

   import org.junit.jupiter.api.Test;
   import static org.junit.jupiter.api.Assertions.assertEquals;

   class MyServiceTest {

       @Test
       void testOperation() {
           int result = 2 + 2;
           assertEquals(4, result);
       }
   }
   ```
3. **Reactive Streams Testing**: When testing Reactor `Flux` or `Mono` publishers (e.g. in `backend:terminal` or
   `backend:api`), use `StepVerifier`:
   ```java
   StepVerifier.create(publisher)
       .expectNext(expectedValue)
       .verifyComplete();
   ```
4. **Spring Boot Integration Tests**:
    - Annotate test class with `@SpringBootTest`.
    - Provide in-memory test configuration (such as `spring.datasource.url=jdbc:h2:mem:coredb;DB_CLOSE_DELAY=-1` in
      `src/test/resources/application.properties`). `:backend:core` tests use their own changelog,
      `db/changelog/core-test.xml`; `:app` tests use `application-test.properties`.

---

## 3. Additional Development Information

- **Technology Versions** (the source of truth is `gradle.properties`, plus `springModulithVersion` in
  `buildSrc/src/main/groovy/p3d.java-conventions.gradle`):
    - Spring Boot `4.1.1`
    - Spring Modulith `2.1.1`
    - Kotlin `2.4.20`
    - Lombok `9.7.0` via `io.freefair.lombok` plugin
    - Liquibase plugin `3.1.0`
- **Code Style and Conventions**:
    - Java 25 modern features (records, sealed interfaces, pattern matching, switch expressions) are encouraged
      throughout the codebase.
    - Reactive programming paradigms (Project Reactor `Mono`/`Flux`) are used for non-blocking I/O in printer
      communication and web APIs.
    - Lombok annotations (e.g. `@Slf4j`, `@Getter`, `@RequiredArgsConstructor`) are widely utilized for boilerplate
      reduction.
- **Database Migrations**:
    - Each `:backend:core` module owns a Liquibase changelog under `backend/core/src/main/resources/db/changelog/`
      (`printers.xml`, `gcode-files.xml`, `jobs.xml`, `identity.xml`, `sessions.xml`, `modulith-events.xml`).
    - The application's master changelog, `app/src/main/resources/db/changelog/db.changelog-master.xml`, includes
      them; a new module's changelog must be added there too.
    - The running application stores its H2 database at `./data/printersdb`.
- **Frontend Development**:
    - Located in `frontend/web-ui/src/frontend`.
    - Driven by Vite and Vue 3. When compiled, output assets from `dist` are placed into Spring Boot's static resources
      path via the `:frontend:web-ui:copyVueFiles` task.
