use tauri::{
    plugin::{Builder, TauriPlugin},
    Manager, Runtime,
};

pub use models::*;

#[cfg(desktop)]
mod desktop;
#[cfg(mobile)]
mod mobile;

mod error;
mod models;

pub use error::{Error, Result};

#[cfg(desktop)]
pub use desktop::BtclassicSpp;
#[cfg(windows)]
pub use desktop::imp::core::{open_watch_service, paired_bluetooth_devices, paired_watch};
#[cfg(mobile)]
pub use mobile::BtclassicSpp;

/// [`tauri::App`]、[`tauri::AppHandle`] 和 [`tauri::Window`] 共享同一蓝牙插件实例。
pub trait BtclassicSppExt<R: Runtime> {
    fn btclassic_spp(&self) -> &BtclassicSpp<R>;
}

impl<R: Runtime, T: Manager<R>> crate::BtclassicSppExt<R> for T {
    fn btclassic_spp(&self) -> &BtclassicSpp<R> {
        self.state::<BtclassicSpp<R>>().inner()
    }
}

pub fn init<R: Runtime>() -> TauriPlugin<R> {
    Builder::new("btclassic-spp")
        .setup(|app, api| {
            #[cfg(mobile)]
            let btclassic_spp = mobile::init(app, api)?;
            #[cfg(desktop)]
            let btclassic_spp = {
                #[cfg(target_os = "linux")]
                desktop::imp::init_bluetooth_stack();

                desktop::init(app, api)?
            };
            app.manage(btclassic_spp);
            Ok(())
        })
        .build()
}
