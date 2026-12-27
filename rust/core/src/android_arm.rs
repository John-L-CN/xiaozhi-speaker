use libc::{c_int, c_void, dl_phdr_info, size_t};

type PhdrCallback = unsafe extern "C" fn(*mut dl_phdr_info, size_t, *mut c_void) -> c_int;
type IteratePhdr = unsafe extern "C" fn(Option<PhdrCallback>, *mut c_void) -> c_int;

#[no_mangle]
unsafe extern "C" fn __wrap_dl_iterate_phdr(
    callback: Option<PhdrCallback>,
    data: *mut c_void,
) -> c_int {
    // Rust uses this to symbolize backtraces. Android 4.4's ARM linker does not export it.
    let symbol = unsafe { libc::dlsym(libc::RTLD_DEFAULT, c"dl_iterate_phdr".as_ptr()) };
    if symbol.is_null() {
        return 0;
    }

    // SAFETY: The symbol has the IteratePhdr ABI, and the caller supplies its arguments.
    let iterate: IteratePhdr = unsafe { std::mem::transmute(symbol) };
    unsafe { iterate(callback, data) }
}
