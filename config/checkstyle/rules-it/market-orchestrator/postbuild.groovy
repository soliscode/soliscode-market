// The control passed: the rules' path exceptions hold, and the parent's gates pass on these sources.
def log = new File(basedir, 'build.log').text
assert log.contains('BUILD SUCCESS')
return true
