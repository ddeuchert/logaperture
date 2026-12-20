```mermaid
flowchart LR
    subgraph host["One host or container"]
        logctl["logctl"]
        jvm["Application JVM<br/>with the agent"]
        logctl == "attach" ==> jvm
    end
```
