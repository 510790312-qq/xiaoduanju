package host;

import android.content.Context;

import java.io.File;

/** The Context handed to jar spiders; every directory is inside the sandbox. */
final class SandboxContext extends Context {

    SandboxContext(File sandboxRoot) {
        super(sandboxRoot);
    }
}
