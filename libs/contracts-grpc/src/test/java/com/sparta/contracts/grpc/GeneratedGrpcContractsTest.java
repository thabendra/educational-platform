package com.sparta.contracts.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.sparta.contracts.account.v1.Account;
import com.sparta.contracts.chat.v1.Chat;
import com.sparta.contracts.common.v1.Common;
import com.sparta.contracts.common.v1.Empty;
import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.common.v1.Role;
import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.AreFriendsResponse;
import com.sparta.contracts.engagement.v1.Engagement;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import com.sparta.contracts.hello.v1.Hello;
import com.sparta.contracts.notification.v1.NotificationOuterClass;
import com.sparta.contracts.video.v1.Video;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The generated Java of contracts/proto (CON-02): complete, usable over a real gRPC call, and under the names the
 * services import. The protos themselves are the truth: the methods are counted from the .proto files, not written
 * down here.
 */
class GeneratedGrpcContractsTest {

    private static final Pattern SERVICE = Pattern.compile("(?m)^service\\s+(\\w+)\\s*\\{(.*?)^}", Pattern.DOTALL);
    private static final Pattern RPC = Pattern.compile("\\brpc\\s+(\\w+)\\s*\\(");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^package\\s+([\\w.]+)\\s*;");

    /** The outer class of every proto file: Notification's is NotificationOuterClass (it has a message Notification). */
    private static final List<FileDescriptor> FILES = List.of(Common.getDescriptor(), Account.getDescriptor(),
            Video.getDescriptor(), Engagement.getDescriptor(), Chat.getDescriptor(),
            NotificationOuterClass.getDescriptor(), Hello.getDescriptor());

    @Test
    void everyServiceAndMethodOfTheProtosIsGenerated() throws IOException {
        Map<String, TreeSet<String>> declared = declaredInProtos();
        Map<String, TreeSet<String>> generated = new TreeMap<>();
        for (FileDescriptor file : FILES) {
            for (ServiceDescriptor service : file.getServices()) {
                generated.put(service.getFullName(), new TreeSet<>(service.getMethods().stream()
                        .map(MethodDescriptor::getName).toList()));
            }
        }

        assertThat(generated).isEqualTo(declared);
        assertThat(declared).hasSize(11);   // CON-02 AC-1: 11 services (10, and hello's sample)
        assertThat(declared.values().stream().mapToInt(TreeSet::size).sum())
                .as("methods (CON-02 AC-1)").isEqualTo(108);
    }

    @Test
    void everyServiceHasItsGrpcClassWithEveryMethod() throws ReflectiveOperationException, IOException {
        for (Map.Entry<String, TreeSet<String>> service : declaredInProtos().entrySet()) {
            String fullName = service.getKey();                       // sparta.engagement.v1.FriendService
            String protoPackage = fullName.substring(0, fullName.lastIndexOf('.'));
            String javaPackage = "com.sparta.contracts." + protoPackage.substring("sparta.".length());
            Class<?> grpc = Class.forName(javaPackage + "." + fullName.substring(fullName.lastIndexOf('.') + 1) + "Grpc");

            io.grpc.ServiceDescriptor descriptor = (io.grpc.ServiceDescriptor) grpc.getMethod("getServiceDescriptor")
                    .invoke(null);
            assertThat(descriptor.getName()).isEqualTo(fullName);
            assertThat(descriptor.getMethods())
                    .extracting(io.grpc.MethodDescriptor::getBareMethodName)
                    .containsExactlyInAnyOrderElementsOf(service.getValue());
        }
    }

    @Test
    void aMessageTurnsIntoBytesAndBackUnchanged() throws InvalidProtocolBufferException {
        AreFriendsRequest request = AreFriendsRequest.newBuilder()
                .setUserA("0190a3e2-0000-7000-8000-000000000001")
                .setUserB("0190a3e2-0000-7000-8000-000000000002")
                .build();

        assertThat(AreFriendsRequest.parseFrom(request.toByteArray())).isEqualTo(request);
        assertThat(PageRequest.parseFrom(PageRequest.newBuilder().setFirst(20).setAfter("c").build().toByteArray())
                .getFirst()).isEqualTo(20);
    }

    @Test
    void aServerOnTheImplBaseAnswersARealStubCall() throws IOException {
        String name = InProcessServerBuilder.generateName();
        Server server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new FriendServiceGrpc.FriendServiceImplBase() {
                    @Override
                    public void areFriends(AreFriendsRequest request, StreamObserver<AreFriendsResponse> reply) {
                        reply.onNext(AreFriendsResponse.newBuilder()
                                .setFriends(request.getUserA().equals("alice") && request.getUserB().equals("bob"))
                                .build());
                        reply.onCompleted();
                    }
                })
                .build().start();
        ManagedChannel channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        try {
            FriendServiceGrpc.FriendServiceBlockingStub friends = FriendServiceGrpc.newBlockingStub(channel);

            assertThat(friends.areFriends(AreFriendsRequest.newBuilder().setUserA("alice").setUserB("bob").build())
                    .getFriends()).isTrue();
            assertThat(friends.areFriends(AreFriendsRequest.newBuilder().setUserA("alice").setUserB("eve").build())
                    .getFriends()).isFalse();
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
        }
    }

    @Test
    void theSharedMessagesAreInTheCommonPackage() {
        assertThat(IdRequest.newBuilder().setId("x").build().getId()).isEqualTo("x");
        assertThat(Empty.getDefaultInstance().getSerializedSize()).isZero();
        assertThat(Role.forNumber(0)).isEqualTo(Role.ROLE_UNSPECIFIED);   // enums start with _UNSPECIFIED = 0
        assertThat(Role.valueOf("VENDOR")).isNotNull();                    // values named like GraphQL's
    }

    /** {sparta.<service>.v1.<Service>: its rpc names}, read from the .proto files. */
    private static Map<String, TreeSet<String>> declaredInProtos() throws IOException {
        Path protoDir = Path.of(System.getProperty("sparta.proto-dir"));
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(protoDir)) {
            walk.filter(p -> p.toString().endsWith(".proto")).sorted().forEach(files::add);
        }
        assertThat(files).as("proto files in " + protoDir).hasSize(7);
        Map<String, TreeSet<String>> declared = new TreeMap<>();
        for (Path file : files) {
            String text = Files.readString(file, StandardCharsets.UTF_8).replaceAll("//[^\\n]*", "");
            Matcher pkg = PACKAGE.matcher(text);
            assertThat(pkg.find()).as("package in " + file).isTrue();
            Matcher service = SERVICE.matcher(text);
            while (service.find()) {
                TreeSet<String> methods = new TreeSet<>();
                Matcher rpc = RPC.matcher(service.group(2));
                while (rpc.find()) {
                    methods.add(rpc.group(1));
                }
                declared.put(pkg.group(1) + "." + service.group(1), methods);
            }
        }
        return declared;
    }
}
