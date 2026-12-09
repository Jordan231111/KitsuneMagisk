use rawzip::{CompressionMethod, MAX_CENTRAL_DIRECTORY_RECORD_SIZE, ZipArchive};
use std::error::Error;
use std::fs::File;
use std::io;

/// BusyBox validates deflated data during extraction, but simply copies stored entries.
pub(crate) fn verify_module_zip(path: &str) -> Result<(), Box<dyn Error>> {
    let file = File::open(path)?;
    let mut directory = vec![0; MAX_CENTRAL_DIRECTORY_RECORD_SIZE];
    let zip = ZipArchive::from_seekable(file, &mut directory)?;
    let mut local = vec![0; MAX_CENTRAL_DIRECTORY_RECORD_SIZE];
    let mut entries = zip.entries(&mut directory);
    let mut count = 0;
    // Bound checksum work by the on-disk data size even for overlapping entry ranges.
    let mut remaining = zip.directory_offset();
    while let Some(record) = entries.next_entry()? {
        count += 1;
        let entry = zip.get_entry(record.wayfinder())?;
        let header = entry.local_header(&mut local)?;
        if header.compression_method() != record.compression_method()
            || header.file_path().as_ref() != record.file_path().as_ref()
            || header.flags().is_encrypted() != record.flags().is_encrypted()
            || header.flags().has_data_descriptor() != record.flags().has_data_descriptor()
            || entry.compressed_data_range().1 > zip.directory_offset()
        {
            return Err("inconsistent ZIP entry header".into());
        }
        // The CRC of an encrypted member covers the plaintext. A custom installer
        // may supply its own decryptor or leave optional encrypted entries unused.
        if record.compression_method() != CompressionMethod::STORE || record.flags().is_encrypted()
        {
            continue;
        }
        let size = record.uncompressed_size_hint();
        if size != record.compressed_size_hint() || size > remaining {
            return Err("invalid stored entry size".into());
        }
        if !header.flags().has_data_descriptor()
            && (header.crc32() != record.crc32()
                || header.compressed_size_hint() != size
                || header.uncompressed_size_hint() != size)
        {
            return Err("inconsistent stored entry checksum or size".into());
        }
        remaining -= size;
        let mut reader = entry.verifying_reader(entry.reader());
        io::copy(&mut reader, &mut io::sink())?;
    }
    if count != zip.entries_hint() {
        return Err("inconsistent ZIP directory entry count".into());
    }
    Ok(())
}
