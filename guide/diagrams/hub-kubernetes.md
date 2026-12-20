```mermaid
flowchart LR
    subgraph op["Operator's machine"]
        kubectl["kubectl"]
    end
    api["Kubernetes API server"]
    subgraph cluster["Cluster"]
        subgraph hubpod["Hub pod"]
            cli["logctl --fleet"]
            hub["Hub JVM<br/>HTTPS :8443<br/>holds the private key"]
            cli == "attach" ==> hub
        end
        svc["Hub Service<br/>in-cluster, internal load balancer"]
        svc --> hub
        subgraph app["Application pods"]
            n1["Pod: JVM + agent<br/>holds the pins"]
            n2["Pod: JVM + agent<br/>holds the pins"]
        end
    end
    kubectl -- "exec (RBAC)" --> api --> cli
    n1 -- "connects out, checks the hub's key" --> svc
    n2 -- "connects out" --> svc
```
