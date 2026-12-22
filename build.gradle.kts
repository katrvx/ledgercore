plugins {
    java
    groovy
    application
    jacoco
    id("org.jooq.jooq-codegen-gradle") version "3.21.10"
    id("io.gatling.gradle") version "3.17.0"
}

group = "com.ledgercore"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

val jooqVersion = "3.21.10"
val flywayVersion = "13.15.0"

// the fraud evaluation lives in its own source set, so it never ships inside the app
val evaluation: SourceSet = sourceSets.create("evaluation") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations[evaluation.implementationConfigurationName].extendsFrom(configurations.implementation.get())

dependencies {
    implementation("com.sparkjava:spark-core:2.9.4")
    // spark pins jetty 9.4.48, this moves every jetty module to the last 9.4 release with its security fixes
    implementation(platform("org.eclipse.jetty:jetty-bom:9.4.58.v20250814"))
    implementation("ch.qos.logback:logback-classic:1.6.10")
    implementation("tools.jackson.core:jackson-databind:3.3.1")
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.flywaydb:flyway-core:$flywayVersion")
    implementation("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    implementation("org.jooq:jooq:$jooqVersion")
    implementation("io.lettuce:lettuce-core:7.9.0.RELEASE")
    // lets the jdbc url point at a cloud sql instance by name, with tls and iam, no open database port
    runtimeOnly("com.google.cloud.sql:postgres-socket-factory:1.31.3")

    jooqCodegen("org.jooq:jooq-meta-extensions:$jooqVersion")

    testImplementation(platform("org.apache.groovy:groovy-bom:4.0.34"))
    testImplementation("org.apache.groovy:groovy-json")
    testImplementation("org.apache.groovy:groovy-sql")
    testImplementation("org.spockframework:spock-core:2.5-groovy-4.0")
    testImplementation("org.testcontainers:testcontainers-postgresql:2.0.5")
    testImplementation(evaluation.output)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val migrations = layout.projectDirectory.dir("src/main/resources/db/migration")
val generatedJooq = layout.buildDirectory.dir("generated-sources/jooq")

// jooq reads the flyway scripts directly, so the build does not need a database
jooq {
    configuration {
        generator {
            database {
                name = "org.jooq.meta.extensions.ddl.DDLDatabase"
                properties {
                    property {
                        key = "scripts"
                        value = migrations.asFile.path + "/*.sql"
                    }
                    property {
                        key = "sort"
                        value = "flyway"
                    }
                    property {
                        key = "defaultNameCase"
                        value = "lower"
                    }
                }
            }
            target {
                packageName = "com.ledgercore.jooq"
                directory = generatedJooq.get().asFile.path
            }
        }
    }
}

tasks.named("jooqCodegen") {
    inputs.dir(migrations)
    outputs.dir(generatedJooq)
}

sourceSets {
    main {
        java.srcDir(generatedJooq)
    }
}

tasks.compileJava {
    dependsOn(tasks.named("jooqCodegen"))
}

application {
    mainClass = "com.ledgercore.App"
}

// show deprecated calls in the build output instead of a one-line note
tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-Xlint:deprecation")
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("fraudEvaluation") {
    description = "Runs the fraud rules on 10,000 synthetic labeled transactions and writes docs/fraud-evaluation.md"
    group = "verification"
    classpath = evaluation.runtimeClasspath
    mainClass = "com.ledgercore.evaluation.FraudEvaluation"
    // seed 1 was only used to debug the generator, the report uses seed 2
    args("2", layout.projectDirectory.file("docs/fraud-evaluation.md").asFile.path)
}

// generated jooq classes are not my code, so they don't count for coverage
val coveredClasses = sourceSets.main.get().output.classesDirs.asFileTree.matching {
    exclude("com/ledgercore/jooq/**")
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    classDirectories.setFrom(coveredClasses)
    reports {
        xml.required = true
        html.required = true
    }
}

tasks.jacocoTestCoverageVerification {
    dependsOn(tasks.test)
    classDirectories.setFrom(coveredClasses)
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.80".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestReport, tasks.jacocoTestCoverageVerification)
}

// load test settings come from -P properties, scripts/load-test.sh sets them for every run
// the gatling jvm keeps the plugin defaults (-Xmx1G and the --add-opens gatling needs)
gatling {
    systemProperties = mapOf(
        "baseUrl" to (findProperty("baseUrl") ?: "http://localhost:8080"),
        "accounts" to (findProperty("accounts") ?: "1000"),
        "rate" to (findProperty("rate") ?: "50"),
        "seconds" to (findProperty("seconds") ?: "30"))
}

// the simulation is only run by scripts/load-test.sh, but check keeps it compiling
tasks.check {
    dependsOn(tasks.named("compileGatlingJava"))
}
