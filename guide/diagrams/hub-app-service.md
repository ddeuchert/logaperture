```mermaid
flowchart LR
    subgraph op["Operator's machine"]
        sshc["ssh"]
    end
    subgraph vnet["Virtual network"]
        subgraph vm["Hub's Linux host"]
            cli["logctl --fleet<br/>as the hub's account"]
            hub["Hub JVM<br/>HTTPS :8443<br/>holds the private key"]
            cli == "attach" ==> hub
        end
        subgraph app["App Service app, VNet-integrated"]
            n1["Instance: JVM + agent<br/>holds the pins"]
            n2["Instance: JVM + agent<br/>holds the pins"]
        end
    end
    sshc -- "SSH, from your address only" --> cli
    n1 -- "connects out, checks the hub's key" --> hub
    n2 -- "connects out" --> hub
```
