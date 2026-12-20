```mermaid
flowchart LR
    subgraph op["Operator's machine"]
        cli["logctl --target appservice:…"]
        az["az, signed in"]
        ssh["ssh"]
        cli --> az
        cli --> ssh
    end
    scm["The app's SCM site<br/>tunnel per instance"]
    subgraph inst["Each App Service instance"]
        sshd["App Service's SSH server"]
        node["logctl"]
        jvm["Application JVM<br/>with the agent"]
        sshd --> node
        node == "attach" ==> jvm
    end
    az -- "HTTPS (Azure sign-in)" --> scm
    ssh -- "through the tunnel" --> scm --> sshd
```
