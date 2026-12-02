//! Stores exactly one thing: the paired phone's Bluetooth MAC address and a
//! display name, via the Secret Service D-Bus API (GNOME Keyring). The MAC
//! is treated purely as "which device to talk to", never as a credential —
//! authentication happens via Bluetooth pairing + the per-session AEAD key
//! in `protocol.rs`, not via knowledge of this address.

use anyhow::Result;
use secret_service::{EncryptionType, SecretService};
use std::collections::HashMap;

const APP_ATTR: (&str, &str) = ("application", "airdrop-lan");

pub async fn save_device(mac: &str, name: &str) -> Result<()> {
    let ss = SecretService::connect(EncryptionType::Dh).await?;
    let collection = ss.get_default_collection().await?;

    let mut attrs = HashMap::new();
    attrs.insert(APP_ATTR.0, APP_ATTR.1);
    attrs.insert("mac", mac);

    collection
        .create_item(
            "airdrop-lan paired device",
            attrs,
            name.as_bytes(),
            true, // replace existing item with the same attributes
            "text/plain",
        )
        .await?;
    Ok(())
}

pub async fn load_device() -> Result<Option<(String, String)>> {
    let ss = SecretService::connect(EncryptionType::Dh).await?;
    let collection = ss.get_default_collection().await?;

    let mut attrs = HashMap::new();
    attrs.insert(APP_ATTR.0, APP_ATTR.1);

    let items = collection.search_items(attrs).await?;
    if let Some(item) = items.first() {
        let item_attrs = item.get_attributes().await?;
        let mac = item_attrs.get("mac").cloned().unwrap_or_default();
        let secret = item.get_secret().await?;
        let name = String::from_utf8_lossy(&secret).to_string();
        return Ok(Some((mac, name)));
    }
    Ok(None)
}

pub async fn forget_device() -> Result<()> {
    let ss = SecretService::connect(EncryptionType::Dh).await?;
    let collection = ss.get_default_collection().await?;

    let mut attrs = HashMap::new();
    attrs.insert(APP_ATTR.0, APP_ATTR.1);

    for item in collection.search_items(attrs).await? {
        item.delete().await?;
    }
    Ok(())
}
