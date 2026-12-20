```mermaid
sequenceDiagram
    participant N as Instance (holds the pins)
    participant H as Hub (holds the private key)
    N->>H: connects out over TLS
    H->>N: its public key, and a handshake signature made with its private key
    Note over N: Is the signature valid for that public key?<br/>Is the key's SHA-256 one of the pins?
    alt both yes
        N->>H: join token, then requests
        H->>N: the fleet's settings
    else either no
        N--xH: handshake fails: nothing is sent, not even the token
    end
```
