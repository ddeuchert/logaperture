```mermaid
flowchart LR
    subgraph op["Operator's machine"]
        cli["logctl --target k8s:…"]
        kubectl["kubectl"]
        cli --> kubectl
    end
    api["Kubernetes API server"]
    kubelet["kubelet"]
    subgraph pod["Each pod's container"]
        node["logctl"]
        jvm["Application JVM<br/>with the agent"]
        node == "attach" ==> jvm
    end
    kubectl -- "exec (RBAC)" --> api --> kubelet --> node
```
