use crate::util::*;
use std::fs::File;
use std::io::{BufReader, Read};
use std::path::Path;

pub struct Zip(pub zip::ZipArchive<BufReader<File>>);

impl Zip {
    pub fn open(p: &Path) -> Res<Zip> {
        let f = File::open(p).map_err(err("open"))?;
        Ok(Zip(zip::ZipArchive::new(BufReader::new(f)).map_err(err("not a valid zip container"))?))
    }
    pub fn names(&self) -> Vec<String> {
        self.0.file_names().filter_map(|n| n.ok().map(|n| n.into_owned())).collect()
    }
    fn read_entry(mut f: impl Read) -> Res<Vec<u8>> {
        let mut v = vec![];
        let n = f.by_ref().take(300 << 20).read_to_end(&mut v).map_err(err("unzip"))?;
        if n >= 300 << 20 { return Err("archive entry too large".into()) }
        Ok(v)
    }
    pub fn get(&mut self, name: &str) -> Option<Vec<u8>> {
        if let Ok(f) = self.0.by_name(name) {
            return Self::read_entry(f).ok();
        }
        let real = self.names().into_iter().find(|n| n.eq_ignore_ascii_case(name))?;
        self.0.by_name(&real).ok().and_then(|f| Self::read_entry(f).ok())
    }
}
