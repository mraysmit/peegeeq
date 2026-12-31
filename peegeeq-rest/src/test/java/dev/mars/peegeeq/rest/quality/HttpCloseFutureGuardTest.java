package dev.mars.peegeeq.rest.quality;

import dev.mars.peegeeq.test.categories.TestCategories;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LineNumber;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static java.lang.constant.ConstantDescs.CD_void;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks direct discards in compiled REST tests, including compiler-generated lambda bodies. */
@Tag(TestCategories.CORE)
class HttpCloseFutureGuardTest {
    private static final Set<String> RECEIVERS = Set.of(
            "io/vertx/core/http/HttpClient", "io/vertx/core/http/HttpConnection",
            "io/vertx/core/http/WebSocket", "io/vertx/core/http/WebSocketClient");

    @Test
    void restTestsObserveHttpCloseFutures() throws Exception {
        Path root = Path.of(HttpCloseFutureGuardTest.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).resolve("dev/mars/peegeeq/rest");
        List<String> violations = new ArrayList<>();
        ClassFile parser = ClassFile.of();
        try (var files = Files.walk(root)) {
            var classes = files.filter(p -> p.toString().endsWith(".class")).sorted().toList();
            assertTrue(classes.contains(root.resolve("quality/HttpCloseFutureGuardTest.class")),
                    "REST test classes are missing from " + root);
            for (var file : classes) {
                violations.addAll(discardedCloses(parser.parse(file)));
            }
        }
        assertTrue(violations.isEmpty(), () -> "Await HTTP cleanup in the test's Future chain.\n"
                + String.join("\n", violations));
    }

    private static List<String> discardedCloses(ClassModel model) {
        List<String> violations = new ArrayList<>();
        for (var method : model.methods()) {
            if (method.code().isEmpty()) continue;
            int line = 0;
            InvokeInstruction pending = null;
            for (var element : method.code().orElseThrow()) {
                if (element instanceof LineNumber number) line = number.line();
                if (!(element instanceof Instruction instruction)) continue;
                if (pending != null && instruction.opcode() == Opcode.POP) {
                    violations.add(model.thisClass().asInternalName() + "." + method.methodName().stringValue()
                            + ":" + line + " discarded " + pending.owner().asInternalName() + ".close()");
                }
                pending = instruction instanceof InvokeInstruction call
                        && call.name().equalsString("close")
                        && call.type().stringValue().endsWith(")Lio/vertx/core/Future;")
                        && RECEIVERS.contains(call.owner().asInternalName()) ? call : null;
            }
        }
        return violations;
    }

    /** Build a class in memory so the test exercises real instructions without opening a client. */
    @Test
    void detectsOnlyDiscardedAsyncCloses() {
        ClassFile parser = ClassFile.of();
        var future = ClassDesc.of("io.vertx.core.Future");
        var client = ClassDesc.of("io.vertx.core.http.HttpClient");
        var web = ClassDesc.of("io.vertx.ext.web.client.WebClient");
        byte[] fixture = parser.build(ClassDesc.of("CloseExamples"), builder -> {
            builder.withMethodBody("discard", MethodTypeDesc.of(CD_void, client), ClassFile.ACC_STATIC,
                    code -> code.aload(0).invokeinterface(client, "close", MethodTypeDesc.of(future)).pop().return_());
            builder.withMethodBody("forward", MethodTypeDesc.of(future, client), ClassFile.ACC_STATIC,
                    code -> code.aload(0).invokeinterface(client, "close", MethodTypeDesc.of(future)).areturn());
            builder.withMethodBody("sync", MethodTypeDesc.of(CD_void, web), ClassFile.ACC_STATIC,
                    code -> code.aload(0).invokeinterface(web, "close", MethodTypeDesc.of(CD_void)).return_());
        });
        assertEquals(List.of("CloseExamples.discard:0 discarded io/vertx/core/http/HttpClient.close()"),
                discardedCloses(parser.parse(fixture)));
    }
}
