"""Tests of deploy/platform/generate-policies.py (PLT-11 AC-10). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import copy
import importlib.util
import io
import os
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "generate_policies", os.path.join(HERE, "..", "platform", "generate-policies.py"))
gp = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gp)

TABLE = {
    "services": ["gateway", "graphql", "account", "chat", "hello"],
    "outside": {
        "local": {"networks": ["10.244.0.0/16"],
                  "pods": {"namespace": "platform", "labels": {"app.kubernetes.io/name": "ingress-nginx"}}},
        "aws": {"networks": ["10.20.0.0/24", "10.20.1.0/24"]},
    },
    "platform_ports": ["management", 4191],
    "calls": [
        {"target": "gateway", "port": "http", "protocol": "HTTP/1", "callers": ["outside"]},
        {"target": "account", "port": "http", "protocol": "HTTP/1", "callers": ["gateway"],
         "routes": [{"path": "/.well-known/jwks.json", "callers": ["gateway", "chat"]}]},
        {"target": "account", "port": "grpc", "protocol": "gRPC", "callers": ["graphql", "chat"]},
        {"target": "gateway-redis", "port": 6379, "external": True, "callers": ["gateway", "graphql"]},
    ],
}


def by(docs, kind, name):
    found = [d for d in docs if d["kind"] == kind and d["metadata"]["name"] == name]
    return found[0] if found else None


class TableCheckTest(unittest.TestCase):

    def problems(self, change):
        t = copy.deepcopy(TABLE)
        change(t)
        with self.assertRaises(gp.TableError) as e:
            gp.check(t)
        return str(e.exception)

    def test_the_example_table_passes(self):
        gp.check(copy.deepcopy(TABLE))

    def test_unknown_caller(self):
        self.assertIn("caller 'video' is not in services",
                      self.problems(lambda t: t["calls"][2]["callers"].append("video")))

    def test_unknown_target(self):
        self.assertIn("target 'video' is not in services", self.problems(lambda t: t["calls"][0].update(target="video")))

    def test_port_must_be_a_chart_port_name(self):
        self.assertIn("port is one of", self.problems(lambda t: t["calls"][0].update(port=8080)))

    def test_protocol(self):
        self.assertIn("protocol is one of", self.problems(lambda t: t["calls"][0].update(protocol="HTTP/2")))

    def test_duplicate_row(self):
        self.assertIn("a second row", self.problems(lambda t: t["calls"].append(dict(t["calls"][0]))))

    def test_a_grpc_route_is_one_method(self):
        for path in ["/x", "/Friends/AreFriends", "/sparta.v1.Friends", "/sparta.v1.Friends/Are-Friends", "/"]:
            self.assertIn("is /<package.Service>/<Method>",
                          self.problems(lambda t: t["calls"][2].update(routes=[{"path": path, "callers": ["chat"]}])),
                          path)

    def test_route_path_slash_is_the_catch_all(self):
        self.assertIn("route path '/'", self.problems(lambda t: t["calls"][1]["routes"][0].update(path="/")))

    def test_self_call(self):
        self.assertIn("account calls itself", self.problems(lambda t: t["calls"][2]["callers"].append("account")))

    def test_self_call_said_with_a_reason_is_allowed(self):
        t = copy.deepcopy(TABLE)
        t["calls"][2]["callers"].append("account")
        t["calls"][2].update({"self": True, "note": "the sample calls its own method"})
        gp.check(t)   # no TableError

    def test_self_call_needs_its_reason(self):
        def no_note(t):
            t["calls"][2]["callers"].append("account")
            t["calls"][2]["self"] = True
            t["calls"][2].pop("note", None)
        self.assertIn("self: true needs a note", self.problems(no_note))

    def test_self_true_needs_the_target_as_a_caller(self):
        self.assertIn("is not one of its callers",
                      self.problems(lambda t: t["calls"][2].update({"self": True, "note": "x"})))

    def test_self_is_a_boolean(self):
        self.assertIn("self is true or false", self.problems(lambda t: t["calls"][2].update({"self": "yes"})))

    def test_external_port_is_a_number(self):
        self.assertIn("external target's port is a number", self.problems(lambda t: t["calls"][3].update(port="redis")))

    def test_local_needs_the_ingress_pods(self):
        self.assertIn("outside.local: no pods", self.problems(lambda t: t["outside"]["local"].pop("pods")))


class GenerateTest(unittest.TestCase):

    def docs(self, env):
        return gp.generate(gp.check(copy.deepcopy(TABLE)), env)

    def test_default_deny_and_platform_ports_come_first(self):
        docs = self.docs("local")
        self.assertEqual(docs[0]["metadata"]["name"], "default-deny-ingress")
        self.assertEqual(docs[0]["spec"], {"podSelector": {}, "policyTypes": ["Ingress"]})
        ports = [p["port"] for p in docs[1]["spec"]["ingress"][0]["ports"]]
        self.assertEqual(ports, ["management", 4191])

    def test_grpc_row_gives_server_mesh_auth_and_network_policy(self):
        docs = self.docs("local")
        server = by(docs, "Server", "account-grpc")
        self.assertEqual(server["spec"]["proxyProtocol"], "gRPC")
        self.assertEqual(server["spec"]["accessPolicy"], "deny")
        self.assertEqual(server["spec"]["port"], "grpc")
        ids = [i["name"] for i in by(docs, "MeshTLSAuthentication", "account-grpc")["spec"]["identityRefs"]]
        self.assertEqual(ids, ["chat", "graphql"])
        policy = by(docs, "AuthorizationPolicy", "account-grpc")
        self.assertEqual(policy["spec"]["targetRef"], {"group": "policy.linkerd.io", "kind": "Server", "name": "account-grpc"})
        np = by(docs, "NetworkPolicy", "allow-account-grpc")
        self.assertEqual(np["spec"]["ingress"][0]["from"][0]["podSelector"]["matchExpressions"][0]["values"],
                         ["chat", "graphql"])
        self.assertEqual(np["spec"]["ingress"][0]["ports"], [{"protocol": "TCP", "port": "grpc"}])
        # Meshed callers arrive on the target's inbound proxy port (found by the kind smoke, AC-3).
        self.assertEqual(np["spec"]["ingress"][1]["from"], np["spec"]["ingress"][0]["from"])
        self.assertEqual(np["spec"]["ingress"][1]["ports"], [{"protocol": "TCP", "port": 4143}])

    def test_outside_only_rows_get_no_proxy_port(self):
        np = by(self.docs("local"), "NetworkPolicy", "allow-gateway-http")
        self.assertEqual(len(np["spec"]["ingress"]), 1, "outside callers are not meshed: the app port only")

    def test_routes_get_one_policy_each_and_a_catch_all(self):
        docs = self.docs("local")
        jwks = "account-http-well-known-jwks-json"
        route = by(docs, "HTTPRoute", jwks)
        self.assertEqual(route["spec"]["rules"][0]["matches"][0]["path"],
                         {"type": "Exact", "value": "/.well-known/jwks.json"})
        self.assertEqual([i["name"] for i in by(docs, "MeshTLSAuthentication", jwks)["spec"]["identityRefs"]],
                         ["chat", "gateway"])
        default = by(docs, "HTTPRoute", "account-http-default")
        self.assertEqual(default["spec"]["rules"][0]["matches"][0]["path"], {"type": "PathPrefix", "value": "/"})
        self.assertEqual([i["name"] for i in by(docs, "MeshTLSAuthentication", "account-http-default")["spec"]["identityRefs"]],
                         ["gateway"])
        self.assertIsNone(by(docs, "AuthorizationPolicy", "account-http"), "a Server with routes is authorized per route")
        # The NetworkPolicy has no paths: every caller of any route may reach the port.
        np = by(docs, "NetworkPolicy", "allow-account-http")
        self.assertEqual(np["spec"]["ingress"][0]["from"][0]["podSelector"]["matchExpressions"][0]["values"],
                         ["chat", "gateway"])

    def test_a_grpc_method_route_is_a_grpcroute_and_the_rest_a_catch_all(self):
        t = copy.deepcopy(TABLE)
        t["calls"][2].update(callers=["graphql"],
                             routes=[{"path": "/sparta.account.v1.Lookup/Find", "callers": ["chat"]}])
        docs = gp.generate(gp.check(t), "local")
        name = "account-grpc-sparta-account-v1-lookup-find"
        route = by(docs, "GRPCRoute", name)
        self.assertEqual(route["apiVersion"], "gateway.networking.k8s.io/v1")
        self.assertEqual(route["spec"]["parentRefs"], [{"group": "policy.linkerd.io", "kind": "Server",
                                                        "name": "account-grpc"}])
        self.assertEqual(route["spec"]["rules"], [{"matches": [{"method": {
            "type": "Exact", "service": "sparta.account.v1.Lookup", "method": "Find"}}]}])
        self.assertEqual(by(docs, "AuthorizationPolicy", name)["spec"]["targetRef"],
                         {"group": "gateway.networking.k8s.io", "kind": "GRPCRoute", "name": name})
        self.assertEqual([i["name"] for i in by(docs, "MeshTLSAuthentication", name)["spec"]["identityRefs"]],
                         ["chat"])
        default = by(docs, "GRPCRoute", "account-grpc-default")
        self.assertEqual(default["spec"]["rules"], [{}], "a rule without matches takes every other method")
        self.assertEqual([i["name"] for i in by(docs, "MeshTLSAuthentication", "account-grpc-default")["spec"]["identityRefs"]],
                         ["graphql"], "the method's caller is not a caller of the rest")
        self.assertIsNone(by(docs, "AuthorizationPolicy", "account-grpc"), "a Server with routes is authorized per route")
        self.assertEqual([d for d in docs if d["kind"] == "HTTPRoute" and "grpc" in d["metadata"]["name"]], [])
        np = by(docs, "NetworkPolicy", "allow-account-grpc")
        self.assertEqual(np["spec"]["ingress"][0]["from"][0]["podSelector"]["matchExpressions"][0]["values"],
                         ["chat", "graphql"])

    def test_each_engagement_lookup_has_its_one_caller(self):
        """ENG-06 AC-4 and ENG-08 AC-4 in the real table: each service-to-service method lets in only its caller, and
        the rest of Engagement (the user-facing EngagementService) only graphql."""
        with open(gp.TABLE, encoding="utf-8") as f:
            docs = gp.generate(gp.check(gp.yaml.safe_load(f)), "aws")
        for method, caller in [("sparta.engagement.v1.FriendService/AreFriends", "chat"),
                               ("sparta.engagement.v1.SubscriptionLookupService/GetSubscribedChannels", "video"),
                               ("sparta.engagement.v1.SubscriptionLookupService/ListSubscribers", "notification")]:
            name = gp.route_name("engagement-grpc", "/" + method)
            service, name_of_method = method.split("/")
            self.assertEqual(by(docs, "GRPCRoute", name)["spec"]["rules"][0]["matches"][0]["method"],
                             {"type": "Exact", "service": service, "method": name_of_method})
            self.assertEqual([i["name"] for i in by(docs, "MeshTLSAuthentication", name)["spec"]["identityRefs"]],
                             [caller], method)
        rest = [i["name"] for i in by(docs, "MeshTLSAuthentication", "engagement-grpc-default")["spec"]["identityRefs"]]
        self.assertEqual(rest, ["graphql"])

    def test_long_route_names_stay_apart(self):
        a = gp.route_name("engagement-grpc", "/sparta.engagement.v1.SubscriptionLookupService/GetSubscribedChannels")
        b = gp.route_name("engagement-grpc", "/sparta.engagement.v1.SubscriptionLookupService/ListSubscribers")
        self.assertNotEqual(a, b)
        for name in (a, b):
            self.assertLessEqual(len(name), 63)
            self.assertRegex(name, r"^[a-z0-9]([-a-z0-9]*[a-z0-9])?$")
        self.assertEqual(gp.route_name("account-http", "/.well-known/jwks.json"), "account-http-well-known-jwks-json",
                         "a short name is unchanged")

    def test_the_same_object_twice_is_refused(self):
        t = copy.deepcopy(TABLE)
        docs = gp.generate(gp.check(t), "local")
        real = gp.generate
        try:
            gp.generate = lambda table, env: docs + [copy.deepcopy(docs[-1])]
            with self.assertRaises(gp.TableError) as e:
                gp.render(t, "local")
        finally:
            gp.generate = real
        self.assertIn("the same object twice", str(e.exception))

    def test_outside_locally_is_the_ingress_pods(self):
        docs = self.docs("local")
        peers = by(docs, "NetworkPolicy", "allow-gateway-http")["spec"]["ingress"][0]["from"]
        self.assertEqual(peers, [{"namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": "platform"}},
                                  "podSelector": {"matchLabels": {"app.kubernetes.io/name": "ingress-nginx"}}}])
        self.assertEqual(by(docs, "AuthorizationPolicy", "gateway-http-outside")["spec"]["requiredAuthenticationRefs"],
                         [{"group": "policy.linkerd.io", "kind": "NetworkAuthentication", "name": "outside"}])
        self.assertIsNone(by(docs, "MeshTLSAuthentication", "gateway-http"))

    def test_outside_on_aws_is_the_public_subnets(self):
        docs = self.docs("aws")
        peers = by(docs, "NetworkPolicy", "allow-gateway-http")["spec"]["ingress"][0]["from"]
        self.assertEqual(peers, [{"ipBlock": {"cidr": "10.20.0.0/24"}}, {"ipBlock": {"cidr": "10.20.1.0/24"}}])
        self.assertEqual(by(docs, "NetworkAuthentication", "outside")["spec"]["networks"],
                         [{"cidr": "10.20.0.0/24"}, {"cidr": "10.20.1.0/24"}])

    def test_external_rows_generate_nothing(self):
        for d in self.docs("aws"):
            self.assertNotIn("redis", d["metadata"]["name"])

    def test_everything_is_in_sparta(self):
        for d in self.docs("local"):
            self.assertEqual(d["metadata"]["namespace"], "sparta")


class CheckModeTest(unittest.TestCase):
    """--check: AC-10, the committed files must match the table."""

    def run_main(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = gp.main(list(args))
        return code, err.getvalue()

    def test_write_then_check_then_hand_edit(self):
        with tempfile.TemporaryDirectory() as d:
            table = os.path.join(d, "allowed-calls.yaml")
            with open(table, "w", encoding="utf-8") as f:
                f.write(gp.yaml.safe_dump(TABLE))
            out = os.path.join(d, "{env}", "out.yaml")
            self.assertEqual(self.run_main("--check", "--table", table, "--out", out)[0], 1, "missing files fail")
            self.assertEqual(self.run_main("--table", table, "--out", out)[0], 0)
            self.assertEqual(self.run_main("--check", "--table", table, "--out", out)[0], 0)
            path = out.format(env="local")
            text = open(path, encoding="utf-8").read().replace("- chat\n", "- video\n", 1)
            with open(path, "w", encoding="utf-8", newline="\n") as f:
                f.write(text)
            code, err = self.run_main("--check", "--table", table, "--out", out)
            self.assertEqual(code, 1)
            self.assertIn("does not match", err)
            self.assertRegex(err, r"(?m)^-\s+- video$")
            self.assertRegex(err, r"(?m)^\+\s+- chat$")

    def test_bad_table_fails(self):
        with tempfile.TemporaryDirectory() as d:
            table = os.path.join(d, "allowed-calls.yaml")
            bad = copy.deepcopy(TABLE)
            bad["calls"][0]["callers"] = ["nobody"]
            with open(table, "w", encoding="utf-8") as f:
                f.write(gp.yaml.safe_dump(bad))
            code, err = self.run_main("--check", "--table", table, "--out", os.path.join(d, "{env}.yaml"))
            self.assertEqual(code, 1)
            self.assertIn("caller 'nobody'", err)

    def test_the_committed_files_match_the_real_table(self):
        self.assertEqual(self.run_main("--check")[0], 0)


if __name__ == "__main__":
    unittest.main()
