plugins {
    id("circaso.impl")
}

// Payments (E2, decision 2026-12-31): the companies that take a user's USDC and pay shillings out for it. Settings,
// switches, the choice of partner, and the record of every request that must never be sent twice; and people's own
// cash-outs (E3). It never holds or signs for USDC, and names no partner: those are adapters in integrations. Account
// status, the verified phone and the sign-in email come from identity's contract, the person's address and the proof
// that they paid from wallet's. It never depends on the ramp, which depends on it.
dependencies {
    implementation(project(":modules:identity:api"))
    implementation(project(":modules:wallet:api"))
    implementation(project(":observability:api"))
    implementation(libs.ktor.server.core)
    implementation(libs.koin.core)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.logback.classic)
    // Infrastructure's test fixtures: the PostgreSQL container for the data-layer tests (infrastructure:api types only).
    testImplementation(testFixtures(project(":infrastructure:impl")))
}
