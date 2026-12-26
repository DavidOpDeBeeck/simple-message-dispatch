dependencies {
    api(project(":smd-api"))
    compileOnly(libs.jackson.databind)

    implementation(libs.guava)
    implementation(libs.reflections)
    implementation(libs.slf4j)
}
