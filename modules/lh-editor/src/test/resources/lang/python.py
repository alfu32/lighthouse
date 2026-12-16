import os
@decorator
class A(B):
    """Doc string
    over lines {"""
    def f(self, x=0x10):
        # comment
        s = '''a
        b'''
        return None if x else True
