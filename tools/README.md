# Test tools

Run these on a computer with Java 17+ before pushing changes to Codec.kt or Receiver.kt.
They need no phone. The Android jar is only used so the classes load; nothing Android runs.

    # one-time setup
    curl -L -o kotlinc.zip https://github.com/JetBrains/kotlin/releases/download/v1.9.24/kotlin-compiler-1.9.24.zip && unzip -q kotlinc.zip
    curl -L -o android.jar https://raw.githubusercontent.com/Sable/android-platforms/master/android-34/android.jar

    # compile the app sources (this is also the quickest syntax check)
    ./kotlinc/bin/kotlinc -jvm-target 17 -cp android.jar app/src/main/java/com/ledcomm/*.kt -d out

    # codec round trip: encode -> frame -> CRC -> decode
    ./kotlinc/bin/kotlinc -cp out tools/CodecTest.kt -d tout
    java -cp "out:tout:kotlinc/lib/kotlin-stdlib.jar" TKt

    # decoder simulation: fake 30/60 fps camera signal with noise and jitter, calls Receiver.decodeAt by reflection
    ./kotlinc/bin/kotlinc -cp "out:android.jar" tools/DecoderSim.kt -d dout
    java -cp "out:dout:kotlinc/lib/kotlin-stdlib.jar:android.jar" DKt

Last known results: Slow (133 ms) and Normal (100 ms) decode 20/20 at 30 fps with noise; Fast (75 ms) 20/20 at 30 fps.
These are simulations. Real torch timing is rougher, so real-phone results will be worse.
