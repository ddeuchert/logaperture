# Copyright 2026 David Deuchert
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# LogAperture Hub on an Azure VM (https://logaperture.org/deploy/hub/): its keys and join token in
# Key Vault, a VM with its own data disk for the hub's storage, and cloud-init.sh, which installs
# the hub on the first boot as https://logaperture.org/fleets/set-up-a-hub/ does by hand.
# Nothing secret is in Terraform's state: the keys are made inside Key Vault, and the join token is
# written once, as a write-only value. The VM has no public address: reach it as you reach your
# other private VMs, or with az vm run-command.

terraform {
  required_version = ">= 1.11"
  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.40"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.7"
    }
    time = {
      source  = "hashicorp/time"
      version = "~> 0.13"
    }
  }
}

provider "azurerm" {
  features {}
  # The subscription comes from ARM_SUBSCRIPTION_ID, or az's current one.
}

variable "resource_group_name" {
  type        = string
  description = "The resource group for the hub."
}

variable "location" {
  type        = string
  description = "The Azure region."
}

variable "name" {
  type        = string
  description = "The hub's name, as logctl and the instances show it; also the prefix of its resources."
  default     = "prod-hub"
}

variable "key_vault_name" {
  type        = string
  description = "A new Key Vault for the hub's keys and token: 3 to 24 letters, digits and hyphens, unique in Azure."
}

variable "subnet_id" {
  type        = string
  description = "The subnet the hub's VM goes in."
}

variable "instances_cidr" {
  type        = string
  description = "The address range the managed instances connect from, such as the App Service apps' integration subnet."
}

variable "logaperture_version" {
  type = string
}

variable "logaperture_sha256" {
  type        = string
  description = "The SHA-256 of logaperture-<version>.zip."
}

variable "logaperture_url" {
  type        = string
  description = "Where the VM downloads the release from. Empty for Maven Central."
  default     = ""
}

variable "join_token_version" {
  type        = number
  description = "Raise it to make a new join token (see the guide for changing a token without a gap)."
  default     = 1
}

variable "vm_size" {
  type        = string
  description = "The VM's size. The hub needs about 1 GB of memory for a few thousand instances."
  default     = "Standard_B2s"
}

variable "admin_ssh_public_key" {
  type        = string
  description = "An SSH public key for the VM's admin account."
}

data "azurerm_client_config" "current" {}

# --8<-- [start:vault]
resource "azurerm_key_vault" "hub" {
  name                       = var.key_vault_name
  resource_group_name        = var.resource_group_name
  location                   = var.location
  tenant_id                  = data.azurerm_client_config.current.tenant_id
  sku_name                   = "standard"
  rbac_authorization_enabled = true
  purge_protection_enabled   = true
  soft_delete_retention_days = 90
}

# Whoever runs Terraform makes the keys and the token.
resource "azurerm_role_assignment" "deployer" {
  scope                = azurerm_key_vault.hub.id
  role_definition_name = "Key Vault Administrator"
  principal_id         = data.azurerm_client_config.current.object_id
}

# A new role assignment can take a few minutes to reach Key Vault; without the wait, the first apply
# can fail with 403 Forbidden.
resource "time_sleep" "deployer_role" {
  create_duration = "90s"
  depends_on      = [azurerm_role_assignment.deployer]
}

# The hub's key and its spare, made inside Key Vault: their private keys never pass through Terraform.
# No automatic renewal: a new key has a new pin, which every instance would have to learn first.
resource "azurerm_key_vault_certificate" "key" {
  for_each     = toset(["hub", "hub-spare"])
  name         = each.key
  key_vault_id = azurerm_key_vault.hub.id

  certificate_policy {
    issuer_parameters {
      name = "Self"
    }
    key_properties {
      exportable = true
      key_type   = "EC"
      curve      = "P-256"
      reuse_key  = true
    }
    secret_properties {
      content_type = "application/x-pkcs12"
    }
    x509_certificate_properties {
      subject            = "CN=${var.name}"
      validity_in_months = 120
      key_usage          = ["digitalSignature"]
    }
  }
  depends_on = [time_sleep.deployer_role]
}

# The join token, written once. Ephemeral and write-only: it is never in Terraform's plan or state.
ephemeral "random_password" "join_token" {
  length  = 43
  special = false
}

resource "azurerm_key_vault_secret" "join_tokens" {
  name             = "join-tokens"
  key_vault_id     = azurerm_key_vault.hub.id
  value_wo         = ephemeral.random_password.join_token.result
  value_wo_version = var.join_token_version
  depends_on       = [time_sleep.deployer_role]
}
# --8<-- [end:vault]

# --8<-- [start:identity]
# The VM reads the hub's key and the join token, and nothing else: not the spare.
resource "azurerm_user_assigned_identity" "hub" {
  name                = "${var.name}-identity"
  resource_group_name = var.resource_group_name
  location            = var.location
}

resource "azurerm_role_assignment" "hub_reads" {
  for_each = {
    # A certificate's private key is read from the secret of the same name, not the certificate.
    key   = "${azurerm_key_vault.hub.id}/secrets/${azurerm_key_vault_certificate.key["hub"].name}"
    token = azurerm_key_vault_secret.join_tokens.resource_versionless_id
  }
  scope                = each.value
  role_definition_name = "Key Vault Secrets User"
  principal_id         = azurerm_user_assigned_identity.hub.principal_id
}
# --8<-- [end:identity]

# --8<-- [start:network]
resource "azurerm_network_security_group" "hub" {
  name                = "${var.name}-nsg"
  resource_group_name = var.resource_group_name
  location            = var.location

  security_rule {
    name                       = "instances-to-hub"
    priority                   = 100
    direction                  = "Inbound"
    access                     = "Allow"
    protocol                   = "Tcp"
    source_address_prefix      = var.instances_cidr
    source_port_range          = "*"
    destination_address_prefix = "*"
    destination_port_range     = "8443"
  }
  security_rule {
    name                       = "nothing-else-to-hub"
    priority                   = 200
    direction                  = "Inbound"
    access                     = "Deny"
    protocol                   = "Tcp"
    source_address_prefix      = "*"
    source_port_range          = "*"
    destination_address_prefix = "*"
    destination_port_range     = "8443"
  }
}

resource "azurerm_network_interface" "hub" {
  name                = "${var.name}-nic"
  resource_group_name = var.resource_group_name
  location            = var.location

  ip_configuration {
    name                          = "internal"
    subnet_id                     = var.subnet_id
    private_ip_address_allocation = "Dynamic"
  }
}

resource "azurerm_network_interface_security_group_association" "hub" {
  network_interface_id      = azurerm_network_interface.hub.id
  network_security_group_id = azurerm_network_security_group.hub.id
}
# --8<-- [end:network]

# --8<-- [start:vm]
resource "azurerm_linux_virtual_machine" "hub" {
  name                  = var.name
  resource_group_name   = var.resource_group_name
  location              = var.location
  size                  = var.vm_size
  admin_username        = "azureuser"
  network_interface_ids = [azurerm_network_interface.hub.id]

  admin_ssh_key {
    username   = "azureuser"
    public_key = var.admin_ssh_public_key
  }

  identity {
    type         = "UserAssigned"
    identity_ids = [azurerm_user_assigned_identity.hub.id]
  }

  os_disk {
    caching              = "ReadWrite"
    storage_account_type = "StandardSSD_LRS"
  }

  source_image_reference {
    publisher = "Canonical"
    offer     = "ubuntu-24_04-lts"
    sku       = "server"
    version   = "latest"
  }

  # Runs once, on the first boot. A change here doesn't reach a VM that exists.
  custom_data = base64encode(templatefile("${path.module}/cloud-init.sh", {
    hub_name            = var.name
    key_vault_name      = azurerm_key_vault.hub.name
    identity_client_id  = azurerm_user_assigned_identity.hub.client_id
    logaperture_version = var.logaperture_version
    logaperture_sha256  = var.logaperture_sha256
    logaperture_url     = var.logaperture_url
  }))

  lifecycle {
    ignore_changes = [custom_data]
  }
}

# The hub's storage, on a disk of its own that outlives the VM.
resource "azurerm_managed_disk" "storage" {
  name                 = "${var.name}-storage"
  resource_group_name  = var.resource_group_name
  location             = var.location
  storage_account_type = "StandardSSD_LRS"
  create_option        = "Empty"
  disk_size_gb         = 16

  lifecycle {
    prevent_destroy = true
  }
}

resource "azurerm_virtual_machine_data_disk_attachment" "storage" {
  managed_disk_id    = azurerm_managed_disk.storage.id
  virtual_machine_id = azurerm_linux_virtual_machine.hub.id
  lun                = 0
  caching            = "None"
}
# --8<-- [end:vm]

output "hub_address" {
  value = "https://${azurerm_network_interface.hub.private_ip_address}:8443"
}

# Public certificates, for working out the pins (the guide shows how).
output "hub_certificate" {
  value = azurerm_key_vault_certificate.key["hub"].certificate_data_base64
}

output "hub_spare_certificate" {
  value = azurerm_key_vault_certificate.key["hub-spare"].certificate_data_base64
}
